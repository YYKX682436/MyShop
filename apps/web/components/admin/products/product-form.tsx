"use client"

import { lazy, Suspense, useCallback, useEffect, useMemo, useRef, useState } from "react"
import { AlertTriangle, ChevronDown, ChevronUp, Loader2, Plus, Trash2 } from "lucide-react"
import { toast } from "sonner"

import { ImageUploadDropzone } from "@/components/admin/image-upload-dropzone"
import { MediaPicker } from "@/components/admin/media-library"
import { SupplierPicker, type SupplierSelection } from "@/components/admin/suppliers/supplier-picker"
import { FormSection, StatusBadge } from "@/components/admin/shared"
import { Button } from "@/components/ui/button"
import { Input } from "@/components/ui/input"
import { Switch } from "@/components/ui/switch"
import { Textarea } from "@/components/ui/textarea"
import { Tabs, TabsContent, TabsList, TabsTrigger } from "@/components/ui/tabs"
import { useLocale } from "@/lib/context"
import { getCategoryChildren, getCategorySelection, getRootCategories } from "@/lib/categories"
import { announceCreatedProduct, invalidateAdminData } from "@/lib/admin-data-invalidation"
import { invalidateAdminAttention } from "@/lib/admin-attention"
import { uploadAdminImage } from "@/lib/admin-image-upload"
import {
  buildPricingPreviewDraft,
  getCardKeyImportAvailability,
  getProductEditorTabForMessage,
  PRODUCT_EDITOR_TABS,
  reorderSpecs,
  shouldResetProductEditorTab,
  toNumberOrNull,
  withCurrentSpecOrder,
  type ProductEditorTab,
} from "@/lib/product-editor"
import { isValidIntegerDraft, isValidMoneyDraft, validateProductTitleDraft } from "@/lib/product-quick-edit"
import { cn, formatYuan } from "@/lib/utils"
import { adminProductApi, adminSupplierApi, adminUserLevelApi, requestOrThrow, type AdminProductUpsertPayload, type SupplierMapping } from "@/services/api"
import type {
  AdminPricingPreview,
  AdminProductDetail,
  Category,
  UserLevel,
} from "@/types"

type DeliveryType = "AUTO" | "MANUAL"
type StockMode = "CARD_KEY" | "MANUAL" | "UNLIMITED" | "SUPPLIER"
type CategoryLoadStatus = "loading" | "ready" | "error"

const MarkdownEditor = lazy(() => import("@/components/admin/markdown-editor").then((module) => ({ default: module.MarkdownEditor })))
const CardKeyImportDialog = lazy(() => import("@/components/admin/products/card-key-import-dialog").then((module) => ({ default: module.CardKeyImportDialog })))

export type ProductSpecDraft = {
  id: string
  name: string
  cost_price: string
  retail_price: string
  visible: boolean
  manual_stock: string
  card_key_count?: number
}

export type OverrideDraft = {
  user_level_id: string
  spec_id: string | null
  price: string
}

/** One aggregate draft owns every editable product value across all tabs. */
export type ProductFormData = {
  title: string
  description: string
  detail_md: string
  agent_notice_text: string
  agent_notice_show_in_detail: boolean
  category_id: string
  cost_price: string
  retail_price: string
  cover_url: string
  low_stock_threshold: string
  spec_enabled: boolean
  is_enabled: boolean
  initial_sales: string
  sort_weight: string
  delivery_type: DeliveryType
  customer_input_fields: { id: string; label: string }[]
  stock_mode: StockMode
  manual_stock: string
  specs: ProductSpecDraft[]
  overrides: OverrideDraft[]
}

type ValidationFailure = {
  tab: ProductEditorTab
  field: string
  message: string
}

function createId() {
  return globalThis.crypto?.randomUUID?.()
    || `xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx`.replace(/[xy]/g, (character) => {
      const random = Math.random() * 16 | 0
      const value = character === "x" ? random : (random & 0x3 | 0x8)
      return value.toString(16)
    })
}

function emptySpec(): ProductSpecDraft {
  return { id: createId(), name: "", cost_price: "", retail_price: "", visible: true, manual_stock: "" }
}

function emptyForm(): Omit<ProductFormData, "specs" | "overrides"> {
  return {
    title: "",
    description: "",
    detail_md: "",
    agent_notice_text: "",
    agent_notice_show_in_detail: false,
    category_id: "",
    cost_price: "",
    retail_price: "",
    cover_url: "",
    low_stock_threshold: "10",
    spec_enabled: false,
    is_enabled: true,
    initial_sales: "0",
    sort_weight: "0",
    delivery_type: "AUTO",
    customer_input_fields: [],
    stock_mode: "CARD_KEY",
    manual_stock: "",
  }
}

function getFormData(product: AdminProductDetail | null): Omit<ProductFormData, "specs" | "overrides"> {
  if (!product) return emptyForm()
  return {
    title: product.title,
    description: product.description || "",
    detail_md: product.detail_md || "",
    agent_notice_text: product.agent_notice_text || "",
    agent_notice_show_in_detail: product.agent_notice_show_in_detail,
    category_id: product.category_id,
    cost_price: product.cost_price == null ? "" : String(product.cost_price),
    retail_price: String(product.retail_price),
    cover_url: product.cover_url || "",
    low_stock_threshold: String(product.low_stock_threshold ?? 10),
    spec_enabled: product.spec_enabled,
    is_enabled: product.is_enabled,
    initial_sales: String(product.initial_sales ?? 0),
    sort_weight: String(product.sort_weight ?? 0),
    delivery_type: product.delivery_type === "MANUAL" ? "MANUAL" : "AUTO",
    customer_input_fields: (product.customer_input_fields || []).map((field) => ({ id: field.id, label: field.label })),
    stock_mode: product.stock_mode || (product.delivery_type === "MANUAL" ? "MANUAL" : "CARD_KEY"),
    manual_stock: product.stock_mode === "MANUAL" && !product.has_specs && product.stock_available != null
      ? String(product.stock_available) : "",
  }
}

function getSpecs(product: AdminProductDetail | null): ProductSpecDraft[] {
  return (product?.specs || []).map((spec) => ({
    id: spec.id,
    name: spec.name,
    cost_price: String(spec.cost_price),
    retail_price: String(spec.retail_price),
    visible: spec.is_visible,
    manual_stock: spec.manual_stock == null ? "" : String(spec.manual_stock),
    card_key_count: spec.card_key_count,
  }))
}

function getOverrides(product: AdminProductDetail | null): OverrideDraft[] {
  return (product?.overrides || []).map((override) => ({
    user_level_id: override.user_level_id,
    spec_id: override.spec_id,
    price: String(override.price),
  }))
}

function getProductDraft(product: AdminProductDetail | null): ProductFormData {
  return { ...getFormData(product), specs: getSpecs(product), overrides: getOverrides(product) }
}

function getInitialPreview(product: AdminProductDetail | null): AdminPricingPreview | null {
  if (!product?.pricing_matrix?.length) return null
  return {
    pricing_matrix: product.pricing_matrix.map((row) => ({
      user_level_id: row.user_level_id,
      user_level_name: row.user_level_name,
      pricing_type: row.pricing_type,
      markup_rate: row.markup_rate,
      spec_id: row.spec_id,
      rule_price: row.default_price,
      override_price: row.override_price,
      final_price: row.final_price,
      pricing_status: "READY",
      retail_capped: row.retail_capped,
      below_cost: row.below_cost,
    })),
    warnings: product.warnings || [],
  }
}

function formatMargin(costValue: string, retailValue: string) {
  const cost = toNumberOrNull(costValue)
  const retail = toNumberOrNull(retailValue)
  if (cost === null || retail === null) return null
  return Number((retail - cost).toFixed(2))
}

function formatMarginRate(costValue: string, retailValue: string) {
  const margin = formatMargin(costValue, retailValue)
  const retail = toNumberOrNull(retailValue)
  if (margin === null || retail === null || retail <= 0) return null
  return (margin / retail) * 100
}

interface ProductFormProps {
  product: AdminProductDetail | null
  categories: Category[]
  categoryStatus: CategoryLoadStatus
  onRetryCategories: () => void
  onSaved: (product: AdminProductDetail, continueRestock: boolean) => void | Promise<void>
  onCancel: () => void
  onDirtyChange?: (dirty: boolean) => void
  onUploadingChange?: (uploading: boolean) => void
  onProductRefresh?: () => Promise<AdminProductDetail | undefined>
  initialTab?: ProductEditorTab
}

export function ProductForm({ product, categories, categoryStatus, onRetryCategories, onSaved, onCancel, onDirtyChange, onUploadingChange, onProductRefresh, initialTab = "basic" }: ProductFormProps) {
  const { t, locale } = useLocale()
  const [draft, setDraft] = useState<ProductFormData>(() => getProductDraft(product))
  const [activeTab, setActiveTab] = useState<ProductEditorTab>(initialTab)
  const [tabErrors, setTabErrors] = useState<Partial<Record<ProductEditorTab, boolean>>>({})
  const [levels, setLevels] = useState<UserLevel[]>([])
  const [levelsLoading, setLevelsLoading] = useState(false)
  const [levelsLoaded, setLevelsLoaded] = useState(false)
  const [preview, setPreview] = useState<AdminPricingPreview | null>(() => getInitialPreview(product))
  const [previewLoading, setPreviewLoading] = useState(false)
  const [previewError, setPreviewError] = useState(false)
  const [saving, setSaving] = useState(false)
  const [detailUploading, setDetailUploading] = useState(false)
  const detailUploadingRef = useRef(false)
  const [dirty, setDirtyState] = useState(false)
  const [cardKeyImportOpen, setCardKeyImportOpen] = useState(false)
  const [supplierMappings, setSupplierMappings] = useState<SupplierMapping[]>([])
  const [supplierSyncing, setSupplierSyncing] = useState(false)
  const [mappingsReady, setMappingsReady] = useState(!product)
  const [supplierChoices, setSupplierChoices] = useState<Record<string, SupplierSelection>>({})
  const [pickerTarget, setPickerTarget] = useState<string | null>(null)
  const dirtyRef = useRef(false)
  const savingRef = useRef(false)
  const savedProductRef = useRef<AdminProductDetail | null>(null)
  const onDirtyChangeRef = useRef(onDirtyChange)
  const fieldRefs = useRef<Record<string, HTMLElement | null>>({})
  const previousProductIdRef = useRef<string | null | undefined>(undefined)
  const categorySelection = getCategorySelection(categories, draft.category_id)
  const rootCategories = getRootCategories(categories)
  const secondaryCategories = getCategoryChildren(categories, categorySelection.primaryId)

  const setDirty = useCallback((nextDirty: boolean) => {
    if (dirtyRef.current === nextDirty) return
    dirtyRef.current = nextDirty
    setDirtyState(nextDirty)
    onDirtyChangeRef.current?.(nextDirty)
  }, [])

  useEffect(() => {
    onDirtyChangeRef.current = onDirtyChange
  }, [onDirtyChange])

  useEffect(() => {
    const nextProductId = product?.id ?? null
    if (previousProductIdRef.current === nextProductId && dirtyRef.current) return
    setDraft(getProductDraft(product))
    if (shouldResetProductEditorTab(previousProductIdRef.current, nextProductId)) {
      savedProductRef.current = product
      setActiveTab(initialTab)
    }
    previousProductIdRef.current = nextProductId
    setTabErrors({})
    setDirty(false)
    setPreview(getInitialPreview(product))
    setPreviewError(false)
    setCardKeyImportOpen(false)
  }, [product, setDirty, initialTab])

  useEffect(() => {
    let active = true
    if (!product?.id) { setMappingsReady(true); return }
    setMappingsReady(false)
    void adminSupplierApi.productMappings(product.id).then(rows => {
      if (active) { setSupplierMappings(rows); setMappingsReady(true) }
    }).catch(error => { if (active) toast.error(error instanceof Error ? error.message : "读取货源关联失败") })
    return () => { active = false }
  }, [product?.id])

  const levelsRequestRef = useRef<Promise<UserLevel[]> | null>(null)

  useEffect(() => {
    if (activeTab !== "pricing" || levelsLoaded || levelsRequestRef.current) return

    setLevelsLoading(true)
    const request = adminUserLevelApi.getList()
    levelsRequestRef.current = request
    void request.then((data) => {
      setLevels(data)
      setLevelsLoaded(true)
    }).catch(() => {
      setLevels([])
      setLevelsLoaded(true)
    }).finally(() => {
      setLevelsLoading(false)
    })
  }, [activeTab, levelsLoaded])

  const uploadImage = useCallback(async (file: File) => (await uploadAdminImage(file, locale)).url, [locale])

  const markDirty = useCallback(() => {
    setDirty(true)
    setTabErrors({})
  }, [setDirty])

  const setField = useCallback(function updateField<K extends keyof ProductFormData>(key: K, value: ProductFormData[K]) {
    markDirty()
    setDraft((current) => ({ ...current, [key]: value }))
  }, [markDirty])

  const registerField = useCallback((field: string) => (node: HTMLElement | null) => {
    fieldRefs.current[field] = node
  }, [])

  const focusField = useCallback((field: string) => {
    window.requestAnimationFrame(() => {
      const node = fieldRefs.current[field]
      node?.scrollIntoView({ block: "center", behavior: "smooth" })
      const target = node?.matches("input, textarea, select, button") ? node : node?.querySelector<HTMLElement>("input, textarea, select, button, [tabindex]") || node
      target?.focus()
    })
  }, [])

  const showValidationFailure = useCallback((failure: ValidationFailure) => {
    setTabErrors({ [failure.tab]: true })
    setActiveTab(failure.tab)
    toast.error(failure.message)
    window.setTimeout(() => focusField(failure.field), 0)
  }, [focusField])

  const handleCoverChange = useCallback((value: string) => setField("cover_url", value), [setField])
  const handleDetailChange = useCallback((value: string) => setField("detail_md", value), [setField])

  const pricingSpecSignature = draft.specs
    .map((spec) => `${spec.id}:${spec.cost_price}:${spec.retail_price}`)
    .sort()
    .join("|")
  const pricingOverrideSignature = draft.overrides
    .map((override) => `${override.user_level_id}:${override.spec_id || ""}:${override.price}`)
    .sort()
    .join("|")
  const pricingDraftSignature = `${draft.spec_enabled}|${draft.cost_price}|${draft.retail_price}|${pricingSpecSignature}|${pricingOverrideSignature}`
  const previewDraft = useMemo(() => buildPricingPreviewDraft({
    spec_enabled: draft.spec_enabled,
    cost_price: draft.cost_price,
    retail_price: draft.retail_price,
    specs: draft.specs,
    overrides: draft.overrides,
  }), [draft.cost_price, draft.overrides, draft.retail_price, draft.spec_enabled, draft.specs])
  const previewDraftRef = useRef(previewDraft)

  useEffect(() => {
    previewDraftRef.current = previewDraft
  }, [previewDraft])

  useEffect(() => {
    if (activeTab !== "pricing" || levelsLoading || !levelsLoaded) {
      setPreviewLoading(false)
      return
    }
    setPreviewLoading(true)
    setPreviewError(false)
    const controller = new AbortController()
    const timer = window.setTimeout(() => {
      void adminProductApi.previewPricing(previewDraftRef.current, controller.signal).then((nextPreview) => {
        if (!controller.signal.aborted) setPreview(nextPreview)
      }).catch(() => {
        if (!controller.signal.aborted) setPreviewError(true)
      }).finally(() => {
        if (!controller.signal.aborted) setPreviewLoading(false)
      })
    }, 250)
    return () => {
      window.clearTimeout(timer)
      controller.abort()
    }
  }, [activeTab, levelsLoaded, levelsLoading, pricingDraftSignature])

  const payload = useMemo<AdminProductUpsertPayload>(() => {
    const visibleRetails = draft.specs
      .filter((spec) => spec.visible)
      .map((spec) => toNumberOrNull(spec.retail_price))
      .filter((price): price is number => price !== null && price > 0)
    const rootRetail = draft.spec_enabled
      ? visibleRetails.length ? Math.min(...visibleRetails) : toNumberOrNull(draft.retail_price)
      : toNumberOrNull(draft.retail_price)
    return {
      title: draft.title.trim(),
      description: draft.description || undefined,
      detail_md: draft.detail_md || undefined,
      agent_notice_text: draft.agent_notice_text,
      agent_notice_show_in_detail: draft.agent_notice_show_in_detail,
      cover_url: draft.cover_url || undefined,
      cost_price: draft.spec_enabled ? null : toNumberOrNull(draft.cost_price),
      retail_price: rootRetail,
      category_id: draft.category_id,
      low_stock_threshold: toNumberOrNull(draft.low_stock_threshold),
      spec_enabled: draft.spec_enabled,
      is_enabled: draft.is_enabled,
      initial_sales: toNumberOrNull(draft.initial_sales),
      sort_weight: toNumberOrNull(draft.sort_weight),
      delivery_type: draft.delivery_type,
      customer_input_fields: draft.customer_input_fields,
      stock_mode: draft.stock_mode,
      manual_stock: draft.stock_mode === "MANUAL" && !draft.spec_enabled
        ? toNumberOrNull(draft.manual_stock) ?? undefined : undefined,
      specs: withCurrentSpecOrder(draft.specs).map((spec) => ({
        id: spec.id,
        name: spec.name.trim(),
        cost_price: toNumberOrNull(spec.cost_price),
        retail_price: toNumberOrNull(spec.retail_price),
        visible: spec.visible,
        sort_order: spec.sort_order,
        manual_stock: draft.stock_mode === "MANUAL" ? toNumberOrNull(spec.manual_stock) ?? undefined : undefined,
      })),
      overrides: draft.overrides.map((override) => ({
        user_level_id: override.user_level_id,
        spec_id: override.spec_id,
        price: toNumberOrNull(override.price),
      })),
    }
  }, [draft])

  const updateSpec = (index: number, patch: Partial<ProductSpecDraft>) => {
    markDirty()
    setDraft((current) => ({
      ...current,
      specs: current.specs.map((spec, currentIndex) => currentIndex === index ? { ...spec, ...patch } : spec),
    }))
  }

  const moveSpec = (index: number, direction: -1 | 1) => {
    markDirty()
    setDraft((current) => ({ ...current, specs: reorderSpecs(current.specs, index, direction) }))
  }

  const removeSpec = (index: number) => {
    const spec = draft.specs[index]
    if (!spec) return
    if (spec.card_key_count && spec.card_key_count > 0) {
      if (!window.confirm(t("admin.deleteSpecDescription").replace("{name}", spec.name).replace("{count}", String(spec.card_key_count)))) return
    } else if (product?.specs.some(existing => existing.id === spec.id)
      && !window.confirm(t("admin.deleteSpecSecretWarning"))) return
    markDirty()
    setSupplierChoices(current => { const next = { ...current }; delete next[spec.id]; return next })
    setDraft((current) => ({
      ...current,
      specs: current.specs.filter((_, currentIndex) => currentIndex !== index),
      overrides: current.overrides.filter((override) => override.spec_id !== spec.id),
    }))
  }

  const updateOverride = (userLevelId: string, specId: string | null, value: string) => {
    markDirty()
    setDraft((current) => {
      const index = current.overrides.findIndex((override) => override.user_level_id === userLevelId && override.spec_id === specId)
      if (!value.trim()) return index < 0 ? current : { ...current, overrides: current.overrides.filter((_, currentIndex) => currentIndex !== index) }
      const next = { user_level_id: userLevelId, spec_id: specId, price: value }
      if (index < 0) return { ...current, overrides: [...current.overrides, next] }
      return { ...current, overrides: current.overrides.map((override, currentIndex) => currentIndex === index ? next : override) }
    })
  }

  const overrideValue = (userLevelId: string, specId: string | null) =>
    draft.overrides.find((override) => override.user_level_id === userLevelId && override.spec_id === specId)?.price || ""

  const validateCustomerFields = (): ValidationFailure | null => {
    if (draft.customer_input_fields.length > 20) return { tab: "inventory", field: "customer-inputs", message: t("admin.customerInputLimit") }
    const labels = new Set<string>()
    for (const field of draft.customer_input_fields) {
      const label = field.label.trim()
      if (!label) return { tab: "inventory", field: `customer-${field.id}`, message: t("admin.customerInputNameRequired") }
      if (label.length > 50) return { tab: "inventory", field: `customer-${field.id}`, message: t("admin.customerInputNameLength") }
      if ([...label].some((character) => /\p{C}/u.test(character))) {
        return { tab: "inventory", field: `customer-${field.id}`, message: t("admin.customerInputNameControl") }
      }
      const normalized = label.toLocaleLowerCase()
      if (!labels.add(normalized)) {
        return {
          tab: "inventory",
          field: `customer-${field.id}`,
          message: t("admin.customerInputDuplicate").replace("{label}", label),
        }
      }
    }
    return null
  }

  const validate = (step?: ProductEditorTab): ValidationFailure | null => {
    const checks = (tab: ProductEditorTab) => !step || step === tab
    const titleError = validateProductTitleDraft(draft.title)
    if (checks("basic") && titleError === "required") return { tab: "basic", field: "title", message: t("admin.productNameRequired") }
    if (checks("basic") && titleError === "length") return { tab: "basic", field: "title", message: t("admin.productNameLength") }
    if (checks("basic") && !draft.category_id) return { tab: "basic", field: "category_id", message: t("admin.categoryRequired") }
    if (checks("basic") && !isValidIntegerDraft(draft.initial_sales, 0)) return { tab: "basic", field: "initial_sales", message: t("admin.initialSalesInvalid") }
    if (checks("basic") && !isValidIntegerDraft(draft.sort_weight)) return { tab: "basic", field: "sort_weight", message: t("admin.sortWeightInvalid") }

    const customerError = validateCustomerFields()
    if (checks("inventory") && customerError) return customerError
    if (checks("inventory") && !isValidIntegerDraft(draft.low_stock_threshold, 0)) {
      return { tab: "inventory", field: "low_stock_threshold", message: t("admin.lowStockThresholdInvalid") }
    }

    if (checks("pricing") && !draft.spec_enabled) {
      if (!isValidMoneyDraft(draft.cost_price, false)) return { tab: "pricing", field: "cost_price", message: t("admin.costPriceRequired") }
      if (!isValidMoneyDraft(draft.retail_price, true)) return { tab: "pricing", field: "retail_price", message: t("admin.retailPriceRequired") }
    }

    if (checks("specs") && draft.spec_enabled && draft.is_enabled && (draft.specs.length === 0 || !draft.specs.some((spec) => spec.visible))) {
      return { tab: "specs", field: "spec-mode", message: t("admin.visibleSpecRequired") }
    }
    const names = new Set<string>()
    for (const spec of draft.specs) {
      if (checks("specs") && !spec.name.trim()) return { tab: "specs", field: `spec-name-${spec.id}`, message: t("admin.specNameRequired") }
      const normalizedName = spec.name.trim().toLocaleLowerCase()
      if (checks("specs") && !names.add(normalizedName)) {
        return {
          tab: "specs",
          field: `spec-name-${spec.id}`,
          message: t("admin.specNameDuplicate").replace("{name}", spec.name.trim()),
        }
      }
      if (checks("pricing") && !isValidMoneyDraft(spec.cost_price, false)) {
        return {
          tab: "pricing",
          field: `spec-cost-${spec.id}`,
          message: t("admin.specCostInvalid").replace("{name}", spec.name || t("admin.unnamed")),
        }
      }
      if (checks("pricing") && !isValidMoneyDraft(spec.retail_price, true)) {
        return {
          tab: "pricing",
          field: `spec-retail-${spec.id}`,
          message: t("admin.specRetailInvalid").replace("{name}", spec.name || t("admin.unnamed")),
        }
      }
      if (checks("inventory") && draft.stock_mode === "MANUAL" && !isValidIntegerDraft(spec.manual_stock, 0)) {
        return {
          tab: "inventory",
          field: `spec-stock-${spec.id}`,
          message: t("admin.specManualStockInvalid").replace("{name}", spec.name || t("admin.unnamed")),
        }
      }
    }

    if (checks("inventory") && draft.stock_mode === "MANUAL" && !draft.spec_enabled && !isValidIntegerDraft(draft.manual_stock, 0)) {
      return { tab: "inventory", field: "manual_stock", message: t("admin.manualStockInvalid") }
    }

    const specIds = new Set(draft.specs.map((spec) => spec.id))
    const keys = new Set<string>()
    for (const override of checks("pricing") ? draft.overrides : []) {
      if (!override.user_level_id || !isValidMoneyDraft(override.price, true)) {
        return { tab: "pricing", field: `override-${override.user_level_id}-${override.spec_id || "product"}`, message: t("admin.overridePriceInvalid") }
      }
      if (draft.spec_enabled && (!override.spec_id || !specIds.has(override.spec_id))) {
        return { tab: "pricing", field: `override-${override.user_level_id}-${override.spec_id || "product"}`, message: t("admin.overrideSpecInvalid") }
      }
      if (!draft.spec_enabled && override.spec_id) {
        return { tab: "pricing", field: `override-${override.user_level_id}-${override.spec_id}`, message: t("admin.overrideSpecInvalid") }
      }
      const target = draft.spec_enabled ? draft.specs.find((spec) => spec.id === override.spec_id) : null
      const retail = target ? toNumberOrNull(target.retail_price) : toNumberOrNull(draft.retail_price)
      if (retail !== null && Number(override.price) > retail) {
        return { tab: "pricing", field: `override-${override.user_level_id}-${override.spec_id || "product"}`, message: t("admin.overrideAboveRetail") }
      }
      const key = `${override.user_level_id}:${override.spec_id || ""}`
      if (!keys.add(key)) return { tab: "pricing", field: `override-${override.user_level_id}-${override.spec_id || "product"}`, message: t("admin.overrideDuplicate") }
    }
    return null
  }

  const defaultFieldForTab = (tab: ProductEditorTab) => {
    if (tab === "basic") return "title"
    if (tab === "specs") return draft.specs[0] ? `spec-name-${draft.specs[0].id}` : "spec-mode"
    if (tab === "pricing") return draft.spec_enabled && draft.specs[0] ? `spec-cost-${draft.specs[0].id}` : "cost_price"
    if (tab === "inventory") return "low_stock_threshold"
    return "detail_md"
  }

  const sourceControl = (key: string) => {
    const choice = supplierChoices[key]
    const mapping = supplierMappings.find(row => (row.spec_id || "root") === key)
    const name = choice ? `${choice.account.name} / ${choice.product.name}${choice.sku.name ? ` / ${choice.sku.name}` : ""}`
      : mapping ? `${mapping.remote_goods_name || mapping.remote_goods_id}${mapping.remote_sku_name ? ` / ${mapping.remote_sku_name}` : ""}` : "未关联"
    const sourceBusy = saving || supplierSyncing || !mappingsReady
    return <div className="flex min-w-0 flex-wrap items-center gap-2">
      <span className="min-w-0 text-sm">{name}</span>
      <Button type="button" variant="outline" size="sm" disabled={sourceBusy} onClick={() => setPickerTarget(key)}>{mapping || choice ? "更换货源" : "选择货源"}</Button>
      {(mapping || choice) && <Button type="button" variant="ghost" size="sm" disabled={sourceBusy} onClick={() => void removeSource(key)}>解除关联</Button>}
      {mapping && !choice && <>
        <Button type="button" variant="outline" size="sm" disabled={sourceBusy || Boolean(mapping.local_state)} onClick={() => void syncSource(mapping, "stock")}>同步库存</Button>
        <Button type="button" variant="outline" size="sm" disabled={sourceBusy || detailUploading || Boolean(mapping.local_state)} onClick={() => void syncSource(mapping, "presentation")}>同步商品资料</Button>
      </>}
    </div>
  }

  const syncSource = async (mapping: SupplierMapping, action: "stock" | "presentation") => {
    if (savingRef.current) return
    const presentation = action === "presentation"
    if (presentation && !window.confirm("同步商品资料将覆盖本地图片、简介、详情和购买提醒，包括这些字段的未保存修改。确定继续？")) return

    savingRef.current = true
    setSupplierSyncing(true)
    const label = presentation ? "商品资料" : "库存"
    try {
      if (presentation) await adminSupplierApi.presentation(mapping.account_id, mapping.remote_goods_id, mapping.product_id)
      else await adminSupplierApi.sync(mapping.account_id, mapping.remote_goods_id)
      invalidateAdminAttention()
      invalidateAdminData("products", "inventory")

      try {
        const latest = await (onProductRefresh ? onProductRefresh() : adminProductApi.getDetail(mapping.product_id))
        if (!latest) return
        savedProductRef.current = latest
        const data = getFormData(latest)
        setDraft(current => {
          if (presentation) return { ...current, cover_url: data.cover_url, description: data.description, detail_md: data.detail_md }
          const costs = new Map(getSpecs(latest).map(spec => [spec.id, spec.cost_price]))
          return {
            ...current,
            cost_price: supplierChoices.root ? current.cost_price : data.cost_price,
            specs: current.specs.map(spec => supplierChoices[spec.id] ? spec : { ...spec, cost_price: costs.get(spec.id) ?? spec.cost_price }),
          }
        })
        toast.success(`${label}已同步`)
      } catch {
        toast.error(`${label}已同步，商品刷新失败`)
      }
    } catch (error) {
      toast.error(error instanceof Error ? error.message : `${label}同步失败`)
    } finally {
      savingRef.current = false
      setSupplierSyncing(false)
    }
  }

  const removeSource = async (key: string) => {
    const mapping = supplierMappings.find(row => (row.spec_id || "root") === key)
    if (supplierChoices[key] && !mapping) { setSupplierChoices(current => { const next = { ...current }; delete next[key]; return next }); markDirty(); return }
    if (!mapping || !window.confirm("解除关联后商品会下架，确定继续？")) return
    try {
      await adminSupplierApi.unbind(mapping.account_id, mapping.id)
      setSupplierMappings(current => current.filter(row => row.id !== mapping.id))
      setSupplierChoices(current => { const next = { ...current }; delete next[key]; return next })
      setDraft(current => ({ ...current, is_enabled: false }))
      if (savedProductRef.current) savedProductRef.current = { ...savedProductRef.current, is_enabled: false }
      markDirty(); toast.success("货源关联已解除，商品已下架")
    } catch (error) { toast.error(error instanceof Error ? error.message : "解除关联失败") }
  }

  const chooseSource = (selection: SupplierSelection) => {
    if (!pickerTarget) return
    markDirty()
    setSupplierChoices(current => ({ ...current, [pickerTarget]: selection }))
    const cost = (Math.ceil(Number(selection.sku.cost) * selection.product.multiple * 100 - 1e-8) / 100).toFixed(2)
    setDraft(current => ({ ...current, is_enabled: false,
      cost_price: pickerTarget === "root" ? cost : current.cost_price,
      specs: current.specs.map(spec => spec.id === pickerTarget ? { ...spec, cost_price: cost } : spec) }))
  }

  const handleSave = async (continueRestock = false) => {
    if (savingRef.current) return
    if (detailUploadingRef.current) { toast.error("请等待图片上传完成"); return }
    const supplierMode = draft.stock_mode === "SUPPLIER"
    const sourceKeys = draft.spec_enabled ? draft.specs.filter(spec => spec.visible).map(spec => spec.id) : ["root"]
    if (supplierMode) {
      if (!mappingsReady) { toast.error("货源关联尚未加载，请稍后重试"); return }
      const missing = sourceKeys.find(key => !supplierChoices[key] && !supplierMappings.some(row => (row.spec_id || "root") === key))
      if (missing) {
        setActiveTab("inventory"); toast.error(`${draft.specs.find(spec => spec.id === missing)?.name || "商品"}尚未选择货源`); return
      }
      const chosen = Object.values(supplierChoices).map(item => `${item.account.id}:${item.product.id}:${item.sku.id}`)
      if (new Set(chosen).size !== chosen.length) { setActiveTab("inventory"); toast.error("同一上游规格不能绑定多个本地规格"); return }
      const moving = Object.entries(supplierChoices).filter(([key, item]) => item.source &&
        (item.source.product_id !== (savedProductRef.current || product)?.id || (item.source.spec_id || "root") !== key))
      if (moving.length && !window.confirm(`所选货源已关联其他商品，保存将移动关联并下架原商品：\n${moving.map(([, item]) => `${item.product.name}：${item.source?.product_name || "原商品"}`).join("\n")}\n确定继续？`)) return
    }
    const failure = validate()
    if (failure) { showValidationFailure(failure); return }
    savingRef.current = true
    setSaving(true)
    try {
      const previous = savedProductRef.current || product
      const existing = supplierMode && previous ? await adminProductApi.getDetail(previous.id) : previous
      const changesSources = supplierMode && Object.keys(supplierChoices).length > 0
      const basePayload = supplierMode ? { ...payload,
        stock_mode: existing?.stock_mode === "SUPPLIER" ? "SUPPLIER" as const : existing?.stock_mode || "CARD_KEY" as const,
        delivery_type: existing?.stock_mode === "SUPPLIER" ? "AUTO" as const : existing?.delivery_type || "AUTO" as const,
        is_enabled: changesSources || existing?.stock_mode !== "SUPPLIER" ? false : payload.is_enabled,
        manual_stock: undefined,
        specs: payload.specs?.map(spec => ({ ...spec, manual_stock: undefined })),
      } : payload
      const saved = existing
        ? await requestOrThrow(() => adminProductApi.update(existing.id, basePayload))
        : await requestOrThrow(() => adminProductApi.create(basePayload))
      invalidateAdminAttention()
      savedProductRef.current = saved
      if (existing) invalidateAdminData("products", "inventory")
      else announceCreatedProduct(saved.id, saved.product_no)
      let currentMappings = supplierMappings
      for (const [key, choice] of Object.entries(supplierChoices)) {
        const target = currentMappings.find(row => (row.spec_id || "root") === key)
        if (!target || target.id !== choice.source?.id) {
          const moving = Boolean(choice.source && (choice.source.product_id !== saved.id || (choice.source.spec_id || "root") !== key))
          try {
            await adminSupplierApi.bind(choice.account.id, choice.product.id, { product_id: saved.id, spec_id: key === "root" ? null : key, remote_sku: choice.sku.id,
              confirmed: true, move_confirmed: moving, expected_target_mapping_id: target?.id || null,
              expected_source_mapping_id: choice.source?.id || null, expected_source_product_id: choice.source?.product_id || null, expected_source_spec_id: choice.source?.spec_id || null })
          } catch (error) {
            // A lost response may follow a committed bind. Confirm the intended
            // association before reporting success or attempting it again.
            const latest = await adminSupplierApi.productMappings(saved.id).catch(() => null)
            if (latest) { currentMappings = latest; setSupplierMappings(latest) }
            const actual = latest?.find(row => (row.spec_id || "root") === key)
            if (!actual || actual.account_id !== choice.account.id || actual.remote_goods_id !== choice.product.id || actual.remote_sku !== choice.sku.id)
              throw new Error(`商品已下架保存；${draft.specs.find(spec => spec.id === key)?.name || "商品"}关联失败：${error instanceof Error ? error.message : "请重试"}`)
          }
        }
        currentMappings = await adminSupplierApi.productMappings(saved.id)
        setSupplierMappings(currentMappings)
        setSupplierChoices(current => { const next = { ...current }; delete next[key]; return next })
      }
      invalidateAdminAttention()
      const completed = supplierMode && changesSources ? await adminProductApi.getDetail(saved.id) : saved
      savedProductRef.current = completed
      toast.success(t("admin.productSaved"))
      setDirty(false)
      await onSaved(completed, continueRestock)
    } catch (requestError: unknown) {
      const message = requestError instanceof Error ? requestError.message : t("admin.saveFailed")
      const tab = getProductEditorTabForMessage(message)
      setTabErrors({ [tab]: true })
      setActiveTab(tab)
      toast.error(message)
      window.setTimeout(() => focusField(defaultFieldForTab(tab)), 0)
    } finally {
      savingRef.current = false
      setSaving(false)
    }
  }

  const moveStep = (direction: -1 | 1) => {
    if (savingRef.current) return
    if (detailUploadingRef.current) { toast.error("请等待图片上传完成"); return }
    if (direction === 1) {
      const failure = validate(activeTab)
      if (failure) { showValidationFailure(failure); return }
    }
    const next = PRODUCT_EDITOR_TABS[PRODUCT_EDITOR_TABS.indexOf(activeTab) + direction]
    if (next) {
      setActiveTab(next)
      window.requestAnimationFrame(() => {
        document.querySelector<HTMLElement>(`[data-testid="product-tab-${next}"]`)?.scrollIntoView({ block: "nearest", inline: "nearest" })
        document.querySelector<HTMLElement>(`[data-testid="product-tab-panel-${next}"]`)?.focus({ preventScroll: true })
      })
    }
  }

  const handleDeliveryChange = (deliveryType: DeliveryType) => {
    markDirty()
    setDraft((current) => ({
      ...current,
      delivery_type: deliveryType,
      stock_mode: deliveryType === "AUTO" ? "CARD_KEY" : current.stock_mode === "CARD_KEY" ? "MANUAL" : current.stock_mode,
    }))
  }

  const toggleSpecMode = (checked: boolean) => {
    if (checked !== draft.spec_enabled && product && !window.confirm(t("admin.specModeSwitchWarning"))) return
    markDirty()
    setSupplierChoices({})
    setDraft((current) => ({
      ...current,
      spec_enabled: checked,
      specs: checked && current.specs.length === 0 ? [emptySpec()] : current.specs,
      overrides: current.overrides.filter((override) => checked ? override.spec_id !== null : override.spec_id === null),
    }))
  }

  const updateCustomerField = (index: number, label: string) => {
    markDirty()
    setDraft((current) => ({
      ...current,
      customer_input_fields: current.customer_input_fields.map((item, itemIndex) => itemIndex === index ? { ...item, label } : item),
    }))
  }

  const removeCustomerField = (index: number) => {
    markDirty()
    setDraft((current) => ({
      ...current,
      customer_input_fields: current.customer_input_fields.filter((_, itemIndex) => itemIndex !== index),
    }))
  }

  const addCustomerField = () => {
    markDirty()
    setDraft((current) => ({
      ...current,
      customer_input_fields: [...current.customer_input_fields, { id: createId(), label: "" }],
    }))
  }

  const addSpec = () => {
    markDirty()
    setDraft((current) => ({ ...current, is_enabled: current.stock_mode === "SUPPLIER" ? false : current.is_enabled, specs: [...current.specs, emptySpec()] }))
  }

  const pricingTargets = draft.spec_enabled
    ? draft.specs.map((spec) => ({ id: spec.id, name: spec.name || t("admin.unnamed") }))
    : [{ id: null, name: t("admin.product") }]
  const matrixRow = (levelId: string, specId: string | null) => preview?.pricing_matrix.find((row) => row.user_level_id === levelId && row.spec_id === specId)

  const tabItems: { value: ProductEditorTab; label: string }[] = [
    { value: "basic", label: t("admin.productTabBasic") },
    { value: "specs", label: t("admin.productTabSpecs") },
    { value: "pricing", label: t("admin.productTabPricing") },
    { value: "inventory", label: t("admin.productTabInventory") },
    { value: "details", label: t("admin.productTabDetails") },
  ]
  const cardKeyImportAvailability = getCardKeyImportAvailability(product, draft.stock_mode, dirty)

  return (
    <form data-testid="product-form" noValidate className="admin-editor-form flex min-w-0 flex-col gap-5" onSubmit={(event) => { event.preventDefault(); if (activeTab === "details") void handleSave(); else moveStep(1) }}>
      <Tabs value={activeTab} onValueChange={(value) => {
          if (detailUploadingRef.current) { toast.error("请等待图片上传完成"); return }
          if (PRODUCT_EDITOR_TABS.includes(value as ProductEditorTab)) setActiveTab(value as ProductEditorTab)
        }}>
        <div className="admin-editor-tabs -mx-1 px-1 py-2">
          <TabsList className="flex h-auto w-full max-w-full justify-start overflow-x-auto p-1" aria-label={t("admin.productEditorHint")}>
            {tabItems.map((tab) => (
              <TabsTrigger key={tab.value} value={tab.value} data-testid={`product-tab-${tab.value}`} className="min-w-max gap-2 px-4 py-2">
                {tab.label}
                {tabErrors[tab.value] && <span className="inline-flex h-4 min-w-4 items-center justify-center rounded-full bg-destructive px-1 text-[10px] leading-none text-destructive-foreground" aria-label={t("admin.tabError")}>!</span>}
              </TabsTrigger>
            ))}
          </TabsList>
        </div>

        <TabsContent value="basic" data-testid="product-tab-panel-basic">
            <FormSection title={t("admin.productBasics")} description={t("admin.productBasicsHint")}>
              <div className="mb-5">
                <div className="mb-2 text-sm font-medium">{t("admin.coverUrl")}</div>
                <ImageUploadDropzone value={draft.cover_url} onChange={handleCoverChange} uploadImage={uploadImage} disabled={saving} />
              </div>
              <div className="grid gap-5 lg:grid-cols-2">
                <label className="flex min-w-0 flex-col gap-1.5 text-sm font-medium lg:col-span-2">
                  {t("admin.productNameReq")}
                  <Input ref={registerField("title")} data-testid="product-title-input" value={draft.title} onChange={(event) => setField("title", event.target.value)} placeholder={t("admin.productNamePlaceholder")} />
                </label>
                <label className="flex min-w-0 flex-col gap-1.5 text-sm font-medium lg:col-span-2">
                  {t("admin.productBrief")}
                  <Input value={draft.description} onChange={(event) => setField("description", event.target.value)} placeholder={t("admin.productBriefPlaceholder")} />
                </label>
                <div className="grid min-w-0 gap-3 sm:grid-cols-2 lg:col-span-2">
                  <label className="flex min-w-0 flex-col gap-1.5 text-sm font-medium">
                    {t("admin.categoryRootLevel")} *
                    <select ref={registerField("category_id")} data-testid="product-category-select" className="h-10 rounded-control border border-input bg-surface px-3 text-sm font-normal disabled:cursor-not-allowed disabled:opacity-60" value={categorySelection.primaryId} onChange={(event) => setField("category_id", event.target.value)} disabled={categoryStatus !== "ready" || rootCategories.length === 0}>
                      <option value="">{categoryStatus === "loading" ? t("common.loading") : t("admin.categoryPlaceholder")}</option>
                      {rootCategories.map((category) => <option key={category.id} value={category.id}>{category.name}</option>)}
                    </select>
                    {categoryStatus === "loading" && <span className="flex items-center gap-1.5 text-xs font-normal text-muted-foreground"><Loader2 className="size-3.5 animate-spin" aria-hidden="true" />{t("common.loading")}</span>}
                    {categoryStatus === "error" && <span className="flex items-center justify-between gap-2 text-xs font-normal text-destructive" role="alert"><span>{t("admin.loadCategoriesFailed")}</span><Button type="button" size="sm" variant="ghost" className="h-7 px-2 text-xs" onClick={onRetryCategories}>{t("common.retry")}</Button></span>}
                  </label>
                  <label className="flex min-w-0 flex-col gap-1.5 text-sm font-medium">
                    {t("admin.categoryChildLevel")}
                  <select className="h-10 rounded-control border border-input bg-surface px-3 text-sm font-normal disabled:cursor-not-allowed disabled:opacity-60" value={categorySelection.secondaryId} onChange={(event) => setField("category_id", event.target.value || categorySelection.primaryId)} disabled={categoryStatus !== "ready" || !categorySelection.primaryId || secondaryCategories.length === 0} aria-label={t("admin.categoryChildLevel")}>
                      <option value="">{secondaryCategories.length === 0 ? t("admin.categoryNoChildren") : t("admin.categoryRootOption")}</option>
                      {secondaryCategories.map((category) => <option key={category.id} value={category.id}>{category.name}</option>)}
                    </select>
                  </label>
                </div>
                <div className="grid gap-3 sm:grid-cols-2">
                  <label className="flex min-w-0 flex-col gap-1.5 text-sm font-medium">
                    {t("admin.initialSales")}
                    <Input ref={registerField("initial_sales")} type="number" min="0" step="1" value={draft.initial_sales} onChange={(event) => setField("initial_sales", event.target.value)} />
                    <span className="text-xs font-normal text-muted-foreground">{t("admin.initialSalesHint")}</span>
                  </label>
                  <label className="flex min-w-0 flex-col gap-1.5 text-sm font-medium">
                    {t("admin.sortWeightLabel")}
                    <Input ref={registerField("sort_weight")} type="number" step="1" value={draft.sort_weight} onChange={(event) => setField("sort_weight", event.target.value)} />
                    <span className="text-xs font-normal text-muted-foreground">{t("admin.sortWeightHint")}</span>
                  </label>
                </div>
                <label className="flex items-center justify-between rounded-control border border-border-subtle bg-surface-muted px-3 py-2.5 lg:col-span-2">
                  <span className="text-sm font-medium">{t("admin.listingStatus")}</span>
                  <Switch checked={draft.is_enabled} disabled={draft.stock_mode === "SUPPLIER" && (!product || product.stock_mode !== "SUPPLIER" || Object.keys(supplierChoices).length > 0)} onCheckedChange={(checked) => setField("is_enabled", checked)} aria-label={t("admin.listingStatus")} />
                </label>
                <fieldset className="lg:col-span-2"><legend className="mb-2 text-sm font-medium">供货方式</legend><div className="flex flex-wrap gap-4 text-sm">
                  <label className="flex items-center gap-2"><input type="radio" name="supply-mode" checked={draft.stock_mode !== "SUPPLIER"} disabled={!mappingsReady || supplierMappings.length > 0} onChange={() => { markDirty(); setSupplierChoices({}); setDraft(current => ({ ...current, is_enabled: false, stock_mode: current.delivery_type === "MANUAL" ? "MANUAL" : "CARD_KEY" })) }} />本地库存</label>
                  <label className="flex items-center gap-2"><input type="radio" name="supply-mode" checked={draft.stock_mode === "SUPPLIER"} onChange={() => { markDirty(); setDraft(current => ({ ...current, stock_mode: "SUPPLIER", delivery_type: "AUTO", is_enabled: false })) }} />上游供货</label>
                </div>{draft.stock_mode === "SUPPLIER" && <p className="mt-2 text-xs text-muted-foreground">配置新货源时商品会下架，完成后可单独上架。</p>}{draft.stock_mode === "SUPPLIER" && !draft.spec_enabled && <div className="mt-3">{sourceControl("root")}</div>}</fieldset>
              </div>
            </FormSection>
        </TabsContent>

        <TabsContent value="specs" data-testid="product-tab-panel-specs">
            <FormSection title={t("admin.productSpecs")} description={t("admin.specsHint")}>
              <div className="flex items-center justify-between rounded-control border border-border-subtle bg-surface-muted px-3 py-2.5">
                <span className="text-sm font-medium">{t("admin.enableMultiSpec")}</span>
                <Switch disabled={product?.stock_mode === "SUPPLIER"} ref={registerField("spec-mode")} checked={draft.spec_enabled} onCheckedChange={toggleSpecMode} aria-label={t("admin.enableMultiSpec")} />
              </div>
              <div className={cn("admin-table-region mt-4", !draft.spec_enabled && "opacity-70")}>
                <table className="w-full min-w-[640px] text-sm">
                  <thead className="bg-surface-muted">
                    <tr>
                      <th className="w-24 px-3 py-2 text-left">{t("admin.specOrder")}</th>
                      <th className="px-3 py-2 text-left">{t("admin.specName")}</th>
                      <th className="w-28 px-3 py-2 text-left">{t("admin.specVisible")}</th>
                      {draft.stock_mode === "SUPPLIER" && <th className="px-3 py-2 text-left">货源</th>}
                      <th className="w-28 px-3 py-2 text-right">{t("admin.actions")}</th>
                    </tr>
                  </thead>
                  <tbody>
                    {draft.specs.map((spec, index) => (
                      <tr key={spec.id} className="border-t border-border-subtle">
                        <td className="px-3 py-2">
                          <div className="flex items-center gap-1">
                            <Button type="button" variant="ghost" size="icon" disabled={index === 0} onClick={() => moveSpec(index, -1)} title={t("admin.moveSpecUp")} aria-label={t("admin.moveSpecUp")}><ChevronUp className="h-4 w-4" aria-hidden="true" /></Button>
                            <span className="w-5 text-center text-xs text-muted-foreground">{index + 1}</span>
                            <Button type="button" variant="ghost" size="icon" disabled={index === draft.specs.length - 1} onClick={() => moveSpec(index, 1)} title={t("admin.moveSpecDown")} aria-label={t("admin.moveSpecDown")}><ChevronDown className="h-4 w-4" aria-hidden="true" /></Button>
                          </div>
                        </td>
                        <td className="px-3 py-2"><Input ref={registerField(`spec-name-${spec.id}`)} value={spec.name} onChange={(event) => updateSpec(index, { name: event.target.value })} placeholder={t("admin.specNamePlaceholder")} /></td>
                        <td className="px-3 py-2"><Switch checked={spec.visible} onCheckedChange={(checked) => updateSpec(index, { visible: checked })} aria-label={`${t("admin.specVisible")} ${spec.name || index + 1}`} /></td>
                        {draft.stock_mode === "SUPPLIER" && <td className="px-3 py-2">{sourceControl(spec.id)}</td>}
                        <td className="px-3 py-2 text-right"><Button type="button" variant="ghost" size="icon" onClick={() => removeSpec(index)} disabled={product?.stock_mode === "SUPPLIER" && product.specs.some(existing => existing.id === spec.id)} aria-label={t("admin.removeSpec")} title={t("admin.removeSpec")}><Trash2 className="h-4 w-4 text-destructive" aria-hidden="true" /></Button></td>
                      </tr>
                    ))}
                  </tbody>
                </table>
                {draft.specs.length === 0 && <p className="border-t border-border-subtle px-3 py-4 text-sm text-muted-foreground">{t("admin.noSpecs")}</p>}
                <div className="border-t border-border-subtle bg-surface-muted/45 p-3"><Button type="button" variant="outline" onClick={addSpec}><Plus className="mr-2 h-4 w-4" aria-hidden="true" />{t("admin.addSpec")}</Button></div>
              </div>
              {!draft.spec_enabled && draft.specs.length > 0 && <p className="mt-2 text-xs text-muted-foreground">{t("admin.storedSpecsHint")}</p>}
            </FormSection>
        </TabsContent>

        <TabsContent value="pricing" data-testid="product-tab-panel-pricing">
            <FormSection title={t("admin.productTabPricing")} description={t("admin.pricingHint")}>
              <div className="admin-table-region overflow-x-auto">
                <table className="w-full min-w-[720px] text-sm">
                  <thead className="bg-surface-muted">
                    <tr>
                      <th className="px-3 py-2 text-left">{t("admin.specification")}</th>
                      <th className="px-3 py-2 text-left">{t("admin.costPriceShort")}</th>
                      <th className="px-3 py-2 text-left">{t("admin.retailPriceShort")}</th>
                      <th className="px-3 py-2 text-left">{t("admin.marginAmount")}</th>
                      <th className="px-3 py-2 text-left">{t("admin.marginRate")}</th>
                    </tr>
                  </thead>
                  <tbody>
                    {!draft.spec_enabled && <tr className="border-t border-border-subtle">
                      <td className="px-3 py-2 font-medium">{t("admin.product")}</td>
                      <td className="px-3 py-2"><Input disabled={draft.stock_mode === "SUPPLIER"} ref={registerField("cost_price")} type="number" min="0" step="0.01" value={draft.cost_price} onChange={(event) => setField("cost_price", event.target.value)} placeholder="0.00" /></td>
                      <td className="px-3 py-2"><Input ref={registerField("retail_price")} type="number" min="0" step="0.01" value={draft.retail_price} onChange={(event) => setField("retail_price", event.target.value)} placeholder="0.00" /></td>
                      <td className={cn("whitespace-nowrap px-3 py-2 font-medium", (formatMargin(draft.cost_price, draft.retail_price) ?? 0) < 0 && "text-warning")}>{formatMargin(draft.cost_price, draft.retail_price) === null ? "—" : formatYuan(formatMargin(draft.cost_price, draft.retail_price) || 0)}</td>
                      <td className="whitespace-nowrap px-3 py-2">{formatMarginRate(draft.cost_price, draft.retail_price) === null ? "—" : `${formatMarginRate(draft.cost_price, draft.retail_price)?.toFixed(2)}%`}</td>
                    </tr>}
                    {draft.spec_enabled && draft.specs.map((spec) => {
                      const margin = formatMargin(spec.cost_price, spec.retail_price)
                      const marginRate = formatMarginRate(spec.cost_price, spec.retail_price)
                      return <tr key={spec.id} className="border-t border-border-subtle">
                        <td className="px-3 py-2 font-medium">{spec.name || t("admin.unnamed")}</td>
                        <td className="px-3 py-2"><Input disabled={draft.stock_mode === "SUPPLIER"} ref={registerField(`spec-cost-${spec.id}`)} type="number" min="0" step="0.01" value={spec.cost_price} onChange={(event) => updateSpec(draft.specs.findIndex((candidate) => candidate.id === spec.id), { cost_price: event.target.value })} placeholder="0.00" /></td>
                        <td className="px-3 py-2"><Input ref={registerField(`spec-retail-${spec.id}`)} type="number" min="0" step="0.01" value={spec.retail_price} onChange={(event) => updateSpec(draft.specs.findIndex((candidate) => candidate.id === spec.id), { retail_price: event.target.value })} placeholder="0.00" /></td>
                        <td className={cn("whitespace-nowrap px-3 py-2 font-medium", margin !== null && margin < 0 && "text-warning")}>{margin === null ? "—" : formatYuan(margin)}</td>
                        <td className="whitespace-nowrap px-3 py-2">{marginRate === null ? "—" : `${marginRate.toFixed(2)}%`}</td>
                      </tr>
                    })}
                  </tbody>
                </table>
                {draft.spec_enabled && draft.specs.length === 0 && <p className="border-t border-border-subtle px-3 py-4 text-sm text-muted-foreground">{t("admin.noSpecs")}</p>}
              </div>

              <div className="mt-8 border-t border-border-subtle pt-6">
                <h3 className="text-sm font-semibold text-foreground">{t("admin.pricingSection")}</h3>
                <p className="mt-1 text-sm text-muted-foreground">{t("admin.pricingHint")}</p>
                {levelsLoading ? <div className="mt-4 flex items-center gap-2 text-sm text-muted-foreground"><Loader2 className="h-4 w-4 animate-spin" aria-hidden="true" />{t("common.loading")}</div> : levels.length === 0 ? <p className="mt-4 text-sm text-muted-foreground">{t("admin.noUserLevels")}</p> : (
                  <div className="admin-table-region mt-4">
                    <table className="w-full min-w-[1050px] text-sm">
                      <thead className="bg-surface-muted">
                        <tr>
                          <th className="px-3 py-2 text-left">{t("admin.userLevel")}</th>
                          <th className="px-3 py-2 text-left">{t("admin.specification")}</th>
                          <th className="px-3 py-2 text-left">{t("admin.pricingRule")}</th>
                          <th className="px-3 py-2 text-left">{t("admin.rulePrice")}</th>
                          <th className="px-3 py-2 text-left">{t("admin.customPrice")}</th>
                          <th className="px-3 py-2 text-left">{t("admin.actualPrice")}</th>
                        </tr>
                      </thead>
                      <tbody>{levels.filter((level) => level.enabled).flatMap((level) => pricingTargets.map((target) => {
                        const row = matrixRow(level.id, target.id)
                        const isMarkup = level.pricing_type === "COST_MARKUP"
                        const overrideField = `override-${level.id}-${target.id || "product"}`
                        const pendingLabel = row?.pricing_status === "WAITING_COST" ? t("admin.pricingWaitingCost") : t("admin.pricingWaitingRetail")
                        return <tr key={`${level.id}:${target.id || "product"}`} className="border-t border-border-subtle">
                          <td className="px-3 py-2 font-medium">{level.name}</td>
                          <td className="px-3 py-2">{target.name}</td>
                          <td className="px-3 py-2">{isMarkup ? `${t("admin.costMarkup")} ${level.markup_rate ?? 0}%` : t("admin.retailPricing")}</td>
                          <td className="whitespace-nowrap px-3 py-2">{row?.rule_price == null ? <StatusBadge tone="neutral" label={pendingLabel} /> : formatYuan(row.rule_price)}</td>
                          <td className="px-3 py-2"><Input ref={registerField(overrideField)} className="w-36" type="number" min="0.01" step="0.01" value={overrideValue(level.id, target.id)} onChange={(event) => updateOverride(level.id, target.id, event.target.value)} placeholder={t("admin.noCustomPrice")} /></td>
                          <td className={cn("whitespace-nowrap px-3 py-2 font-medium", row?.below_cost && "text-warning")}>
                            {row?.final_price == null ? <StatusBadge tone="neutral" label={pendingLabel} /> : <span>{formatYuan(row.final_price)}</span>}
                            <span className="ml-2 inline-flex gap-1 align-middle">
                              {row?.retail_capped && <StatusBadge tone="info" label={t("admin.retailCap")} />}
                              {row?.below_cost && <StatusBadge tone="warning" label={t("admin.belowCost")} />}
                            </span>
                          </td>
                        </tr>
                      }))}</tbody>
                    </table>
                  </div>
                )}
                {previewLoading && <p className="mt-2 text-xs text-muted-foreground">{t("admin.previewUpdating")}</p>}
                {previewError && <p className="mt-2 text-xs text-warning">{t("admin.pricingPreviewFailed")}</p>}
                {preview?.warnings.map((warning) => <div key={warning} className="admin-warning-callout mt-3 flex items-start gap-2 rounded-card p-3 text-sm"><AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />{warning}</div>)}
              </div>
            </FormSection>
        </TabsContent>

        <TabsContent value="inventory" data-testid="product-tab-panel-inventory">
            <FormSection title={t("admin.inventorySettings")} description={t("admin.inventorySettingsHint")}>
              <div className="grid gap-5 lg:grid-cols-2">
                <div className="flex flex-col gap-1.5 text-sm font-medium">
                  {t("admin.deliveryMethod")}
                  <div className="grid grid-cols-2 gap-2">
                    {(["AUTO", "MANUAL"] as const).map((deliveryType) => <Button key={deliveryType} type="button" variant={draft.delivery_type === deliveryType ? "default" : "outline"} onClick={() => handleDeliveryChange(deliveryType)} disabled={draft.stock_mode === "SUPPLIER"}>{deliveryType === "AUTO" ? t("admin.autoDelivery") : t("admin.manualDelivery")}</Button>)}
                  </div>
                </div>
                <label className="flex flex-col gap-1.5 text-sm font-medium">
                  {t("admin.stockMode")}
                  <select disabled={draft.stock_mode === "SUPPLIER"} className="h-10 rounded-control border border-input bg-surface px-3 text-sm" value={draft.stock_mode} onChange={(event) => setField("stock_mode", event.target.value as StockMode)}>
                    {draft.stock_mode === "SUPPLIER" && <option value="SUPPLIER">供应商库存</option>}
                    {draft.delivery_type === "AUTO" && <option value="CARD_KEY">{t("admin.cardKeyStock")}</option>}
                    {draft.delivery_type === "MANUAL" && <><option value="MANUAL">{t("admin.manualStock")}</option><option value="UNLIMITED">{t("admin.unlimitedStock")}</option></>}
                  </select>
                  <span className="text-xs font-normal text-muted-foreground">{t("admin.stockModeHint")}</span>
                </label>
                <label className="flex flex-col gap-1.5 text-sm font-medium">
                  {t("admin.lowStockAlert")}
                  <Input ref={registerField("low_stock_threshold")} type="number" min="0" step="1" value={draft.low_stock_threshold} onChange={(event) => setField("low_stock_threshold", event.target.value)} />
                </label>
                {draft.stock_mode === "MANUAL" && !draft.spec_enabled && <label className="flex flex-col gap-1.5 text-sm font-medium">
                  {t("admin.availableManualStock")}
                  <Input ref={registerField("manual_stock")} type="number" min="0" step="1" value={draft.manual_stock} onChange={(event) => setField("manual_stock", event.target.value)} placeholder="0" />
                  <span className="text-xs font-normal text-muted-foreground">{t("admin.manualStockHint")}</span>
                </label>}
              </div>
              {draft.stock_mode === "SUPPLIER" && <div className="mt-5 space-y-3">{draft.spec_enabled ? draft.specs.map(spec => <div key={spec.id} className="rounded-control border border-border-subtle p-3"><div className="mb-2 text-sm font-medium">{spec.name || "未命名规格"}</div>{sourceControl(spec.id)}</div>) : sourceControl("root")}</div>}

              {draft.stock_mode === "MANUAL" && draft.spec_enabled && <div className="mt-6 rounded-card border border-border-subtle bg-surface-muted/45 p-4">
                <h3 className="text-sm font-semibold">{t("admin.manualStockBySpec")}</h3>
                <div className="mt-3 space-y-3">
                  {draft.specs.length === 0 && <p className="text-sm text-muted-foreground">{t("admin.noSpecs")}</p>}
                  {draft.specs.map((spec, index) => <label key={spec.id} className="flex items-center gap-3 text-sm">
                    <span className="min-w-0 flex-1 truncate">{spec.name || t("admin.unnamed")}</span>
                    <Input ref={registerField(`spec-stock-${spec.id}`)} className="w-32" type="number" min="0" step="1" value={spec.manual_stock} onChange={(event) => updateSpec(index, { manual_stock: event.target.value })} placeholder="0" />
                  </label>)}
                </div>
                <p className="mt-3 text-xs text-muted-foreground">{t("admin.manualStockHint")}</p>
              </div>}

              {draft.stock_mode === "CARD_KEY" && <div className="mt-6 rounded-card border border-border-subtle bg-surface-muted/45 p-4">
                <h3 className="text-sm font-semibold">{t("admin.cardKeyStock")}</h3>
                {draft.spec_enabled ? <div className="mt-3 space-y-2">
                  {draft.specs.length === 0 && <p className="text-sm text-muted-foreground">{t("admin.noSpecs")}</p>}
                  {draft.specs.map((spec) => <div key={spec.id} className="flex items-center justify-between gap-3 text-sm"><span className="min-w-0 truncate">{spec.name || t("admin.unnamed")}</span><StatusBadge tone="info" label={`${t("admin.cardKeyCount")}: ${spec.card_key_count ?? 0}`} /></div>)}
                </div> : <div className="mt-3 flex items-center justify-between text-sm"><span>{t("admin.cardKeyCount")}</span><StatusBadge tone="info" label={product?.stock_available ?? 0} /></div>}
                <p className="mt-3 text-xs text-muted-foreground">{t("admin.stockModeHint")}</p>
                {cardKeyImportAvailability !== "hidden" && <div className="mt-4 flex flex-wrap items-center gap-3">
                  <Button
                    type="button"
                    variant="outline"
                    onClick={() => setCardKeyImportOpen(true)}
                    disabled={saving || cardKeyImportAvailability !== "ready"}
                  >
                    {t("admin.importKeys")}
                  </Button>
                  {cardKeyImportAvailability === "save-product" && <span className="text-xs text-muted-foreground">{t("admin.saveBeforeImportKeys")}</span>}
                  {cardKeyImportAvailability === "save-changes" && <span className="text-xs text-muted-foreground">{t("admin.saveChangesBeforeImportKeys")}</span>}
                </div>}
              </div>}

              {draft.stock_mode === "UNLIMITED" && <div className="mt-6 rounded-card border border-border-subtle bg-surface-muted/45 p-4 text-sm text-muted-foreground">{t("admin.unlimitedStockHint")}</div>}

              <div className="mt-8 border-t border-border-subtle pt-6">
                <h3 className="text-sm font-semibold">{t("admin.customerInputFields")}</h3>
                <p className="mt-1 text-sm text-muted-foreground">{t("admin.customerInputHint")} · {draft.customer_input_fields.length}/20</p>
                <div ref={registerField("customer-inputs")} tabIndex={-1} className="mt-4 space-y-2">
                  {draft.customer_input_fields.map((field, index) => <div className="flex items-center gap-2" key={field.id}>
                    <Input ref={registerField(`customer-${field.id}`)} maxLength={50} value={field.label} onChange={(event) => updateCustomerField(index, event.target.value)} placeholder={t("admin.customerInputPlaceholder")} />
                    <Button type="button" variant="ghost" size="icon" onClick={() => removeCustomerField(index)} aria-label={t("admin.removeCustomerInput")} title={t("admin.removeCustomerInput")}><Trash2 className="h-4 w-4 text-destructive" aria-hidden="true" /></Button>
                  </div>)}
                  <Button type="button" variant="outline" onClick={addCustomerField} disabled={draft.customer_input_fields.length >= 20}><Plus className="mr-2 h-4 w-4" aria-hidden="true" />{t("admin.addCustomerInput")}</Button>
                </div>
                {draft.customer_input_fields.length === 0 && <p className="mt-2 text-xs text-muted-foreground">{t("admin.noCustomerInputFields")}</p>}
              </div>
            </FormSection>
        </TabsContent>

        <TabsContent value="details" data-testid="product-tab-panel-details">
            <FormSection title={t("admin.detailMd")} description={t("admin.detailMdHint")}>
              <div className="mb-6 space-y-3">
                <label htmlFor="agent_notice_text" className="flex flex-col gap-1.5 text-sm font-medium">
                  {t("admin.agentNoticeLabel")}
                  <Textarea
                    id="agent_notice_text"
                    value={draft.agent_notice_text}
                    onChange={(event) => setField("agent_notice_text", event.target.value)}
                    placeholder={t("admin.agentNoticePlaceholder")}
                    rows={4}
                    disabled={saving}
                  />
                </label>
                <label htmlFor="agent_notice_show_in_detail" className="inline-flex cursor-pointer items-center gap-2 text-sm text-foreground">
                  <input
                    id="agent_notice_show_in_detail"
                    type="checkbox"
                    checked={draft.agent_notice_show_in_detail}
                    onChange={(event) => setField("agent_notice_show_in_detail", event.target.checked)}
                    disabled={saving}
                    className="size-4 shrink-0 cursor-pointer rounded border-input accent-primary focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-2"
                  />
                  <span>{t("admin.agentNoticeShowInDetail")}</span>
                </label>
              </div>
              <div ref={registerField("detail_md")} tabIndex={-1}>
                <Suspense fallback={<div className="content-surface min-h-52 p-4 text-sm text-muted-foreground" role="status">{t("common.loading")}</div>}>
                  <MarkdownEditor value={draft.detail_md} onChange={handleDetailChange} uploadImage={uploadImage}
                    onUploadingChange={uploading => { detailUploadingRef.current = uploading; setDetailUploading(uploading); onUploadingChange?.(uploading) }}
                    renderMediaPicker={props => <MediaPicker disabled={props.disabled} onOpen={props.onOpen}
                      onSelect={item => { if (item.url) props.onSelect({ name: item.name, url: item.url }) }} />} />
                </Suspense>
              </div>
            </FormSection>
        </TabsContent>
      </Tabs>

      <div className="static-material action-bar-material sticky bottom-3 z-20 flex flex-wrap justify-end gap-2 p-3">
        <Button type="button" variant="outline" onClick={onCancel} disabled={saving || supplierSyncing || detailUploading}>{t("admin.cancel")}</Button>
        {product && activeTab !== "details" && <Button type="button" variant="outline" onClick={() => void handleSave()} disabled={saving || supplierSyncing}>{t("admin.save")}</Button>}
        {activeTab !== "basic" && <Button type="button" variant="outline" onClick={() => moveStep(-1)} disabled={saving || detailUploading}>{t("admin.previousStep")}</Button>}
        {activeTab === "details" && !product && draft.delivery_type === "AUTO" && draft.stock_mode === "CARD_KEY" && <Button type="button" variant="outline" onClick={() => void handleSave(true)} disabled={saving || detailUploading}>{t("admin.saveAndRestock")}</Button>}
        <Button type="submit" disabled={saving || supplierSyncing || detailUploading}>{saving ? t("admin.saving") : activeTab === "details" ? t("admin.saveAndFinish") : t("admin.nextStep")}</Button>
      </div>
      {cardKeyImportOpen && cardKeyImportAvailability === "ready" && (
        <Suspense fallback={<div className="fixed inset-0 z-[60] flex items-center justify-center bg-black/20" role="status"><div className="static-material rounded-surface px-5 py-4 text-sm text-foreground">{t("common.loading")}</div></div>}>
          <CardKeyImportDialog
            product={product}
            open
            onOpenChange={setCardKeyImportOpen}
            onImported={async () => {
              setCardKeyImportOpen(false)
              try {
                await onProductRefresh?.()
              } catch {
                toast.error(t("admin.loadProductFailed"))
              }
            }}
          />
        </Suspense>
      )}
      <SupplierPicker open={pickerTarget !== null} onOpenChange={open => { if (!open) setPickerTarget(null) }} onSelect={chooseSource} />
    </form>
  )
}
