# MyShop 代码清理与隐藏业务规则

核对日期为 2026-12-06。清理前的本地 `main`、线上 Web 和 API 镜像均指向 `589f02011c5abee6d0970f4414d4140aa6537199`。下文标为「线上」的数值来自当次只读核对。标为「默认」的数值来自代码或部署配置。

## 输错密码会发生什么

**当前线上输错密码不会锁住账号。** 登录服务在密码错误时直接返回错误。生产库已成功执行 V61，用户表原来的失败计数和锁定截止时间两列均已移除，原来的 `login_attempt_limit` 配置也已移除。[登录服务](../apps/api/src/main/java/com/myshop/service/impl/AuthServiceImpl.java) · [V61 迁移](../apps/api/src/main/resources/db/migration/V61__remove_user_login_lock_and_retired_setting.sql)

使用这次打包的 API 和独立 PostgreSQL 数据库实测，普通账号连续输错 15 次均返回凭据错误。第 16 次改用正确密码时收到 HTTP 429，`Retry-After` 为 60 秒。等待后，同一账号用正确密码返回 HTTP 200 并创建数据库会话，账号状态正常，全程无需人工解锁。

| 用户看到的情况 | 实际原因与恢复方法 |
| --- | --- |
| 提示「登录请求过于频繁」 | 同一来源 IP 默认每分钟可提交 15 次登录，成功和失败都占用次数。同一网络出口的用户会共用额度。达到上限后，服务返回 HTTP 429 和重试等待时间，到期自动恢复。后台「风控管理」可以调整。线上使用默认值。[限流过滤器](../apps/api/src/main/java/com/myshop/config/RateLimitFilter.java) |
| 提示账号被禁用 | 管理员手动停用普通用户后，对应会话会失效。可在后台「用户管理」把状态改为启用，用户再重新登录。[用户管理](../apps/web/app/admin/users/page.tsx) · [启停与会话处理](../apps/api/src/main/java/com/myshop/service/impl/AdminUserServiceImpl.java) |
| 提示「请前往账号归属站点登录」 | 账号与分站之间有归属校验。按提示回到所属站点登录，等待限流恢复不会改变归属。[登录服务](../apps/api/src/main/java/com/myshop/service/impl/AuthServiceImpl.java) |
| 忘记密码 | 当前商城未找到公开自助找回入口。普通用户可联系管理员，由后台用户管理重设密码。固定超级管理员在管理员管理页只能查看，该页不能修改、停用或重设这个账号。[普通用户重设入口](../apps/api/src/main/java/com/myshop/controller/AdminUserController.java) · [管理员操作范围](../apps/api/src/main/java/com/myshop/service/impl/AdministratorServiceImpl.java) |

## 下线决定

保留第 3 项发货邮件，继续由部署开关控制。第 1、2、4–9 项已从本地代码移除，包含自定义 CSS、风险订单标记、支付来源告警、六个旧 API 地址、旧 JWT 兑换与两张占位图。旧 JWT 持有人需重新登录；已有数据库会话继续使用。

复核发现风险标记同时用于供应商采购及退款保护。V77 在删除字段前检查遗留标记，有标记时中止迁移，便于先处理这些订单。删除标记后其他采购和退款条件继续生效。既有迁移文件保留原有校验和。

## 会影响经营的其他规则

| 后台位置或生效位置 | 目前的行为 |
| --- | --- |
| 风控管理 · 请求频率 | 线上采用默认值，同一来源 IP 一般 API 每秒 25 次，注册每分钟 5 次。公共上传资源路径有单独处理。客服发消息和售后回复另共享每个 IP 每分钟 30 次的限额，客服这个数值写在服务端。[风控参数](../apps/api/src/main/java/com/myshop/config/RiskConfigPolicy.java) · [适用路径](../apps/api/src/main/java/com/myshop/config/RateLimitFilter.java) |
| 风控管理 · 设备限流 | 线上关闭。开启后，默认每台设备每小时可登录 10 次、注册 10 次、下单 15 次，各自计数。后台可调整。[设备限流](../apps/api/src/main/java/com/myshop/config/DeviceRateLimitFilter.java) |
| 注册图形验证码、人机验证 | 注册图形码为 4 位，有效 5 分钟，提交校验后即消耗，输错需换一张。Cloudflare Turnstile 是额外开关，线上关闭。启用后适用于登录、注册和创建订单，需要部署密钥。外部验证明确失败时拒绝，验证服务异常时按现行策略放行。[图形码](../apps/api/src/main/java/com/myshop/utils/CaptchaUtils.java) · [Turnstile](../apps/api/src/main/java/com/myshop/config/TurnstileFilter.java) |
| 注册身份、用户编号 | 用户名限 3–20 位英文字母、数字、下划线或连字符。用户名与手机号有跨字段冲突检查，停用的分站无法注册。有普通用户后，起始用户编号只读，下一个编号必须大于已分配的最大编号。[注册校验](../apps/api/src/main/java/com/myshop/service/impl/AuthServiceImpl.java) · [编号校验](../apps/api/src/main/java/com/myshop/service/impl/SiteConfigServiceImpl.java) |
| 网站设置 · 登录有效期 | 普通用户线上为 365 天，后台可选 15、30、90、365 天。管理员及超级管理员固定 30 天。符合条件的活跃会话最多每 24 小时续期一次，管理员停用用户等操作可提前使会话失效。[会话服务](../apps/api/src/main/java/com/myshop/service/AuthSessionService.java) |
| 风控管理 · 商品购买 | 默认每笔最多买 50 件，内部配置名 `max_purchase_per_user` 容易被误读为个人累计限额。商品待付订单默认有效 15 分钟，服务每分钟扫描过期订单。旧的每 IP 或每用户待付订单数限制已由 V8 移除。[参数含义](../apps/api/src/main/java/com/myshop/config/RiskConfigPolicy.java) · [订单服务](../apps/api/src/main/java/com/myshop/service/impl/OrderServiceImpl.java) · [V8 迁移](../apps/api/src/main/resources/db/migration/V8__remove_pending_order_limits.sql) |
| 余额充值、会员升级 | 线上充值已开启，金额范围为 ¥0.01–77,777。充值和走在线支付的等级升级交易各有 30 分钟有效期，与商品订单的到期参数分开。[余额与升级交易](../apps/api/src/main/java/com/myshop/service/UserAccountService.java) |
| 余额提现 | 线上已开启，范围为 ¥1–5,000。每个用户同时只能有一笔待处理申请，提交即扣余额，撤销或驳回时退回。复用收款码时只能选最近一笔的收款码。[提现服务](../apps/api/src/main/java/com/myshop/service/WithdrawalService.java) |
| 后台订单退款 | 常规订单退款退到注册买家的站内余额。游客订单不支持走这条后台退款流程。[退款服务](../apps/api/src/main/java/com/myshop/service/impl/OrderRefundServiceImpl.java) |
| 供应商商品 | 库存同步失败或距上次有效同步超过 30 分钟会影响可购状态。采购校验要求买家成交总价严格高于采购成本，还会校验供应商的起购量和上限。[库存规则](../apps/api/src/main/java/com/myshop/supplier/SupplierStockRules.java) · [采购校验](../apps/api/src/main/java/com/myshop/supplier/SupplierPurchasePolicy.java) |
| 分站开通 | 线上允许自助开通，开通费为 ¥0。只有符合等级条件的有效主站普通用户可以自助开通，每人只可拥有一个分站；主站域名前缀和部署配置的保留前缀不能用来开新站。[分站管理](../apps/api/src/main/java/com/myshop/service/SubsiteManagementService.java) |
| 维护模式、低库存提醒 | 线上维护模式关闭，低库存提醒开启。打开维护后，一般买家请求会收到维护提示；后台、认证、客服、支付及供应商回调等仍有明确放行路径。[维护过滤器](../apps/api/src/main/java/com/myshop/config/MaintenanceFilter.java) · [站点设置](../apps/web/app/admin/site-config/page.tsx) |
| 网站设置 · App 与数据备份 | 这两个标签只对主站超级管理员展示。线上 App 壳开关开启，备份设置中的启用开关关闭。现有后台包含备份、导入和恢复入口，涉及权限与数据恢复，本次保留。[设置页](../apps/web/app/admin/site-config/page.tsx) · [备份恢复说明](./BACKUP-RESTORE.md) |
| 售后附件、视频 | 每次售后最多 5 张图，单张上限 10 MiB，整个 multipart 请求上限 30 MiB，同时受这三个限制。视频独立分片，部署默认单文件 1 GiB、单片 8 MiB、处理超时 4 小时。[售后附件](../apps/api/src/main/java/com/myshop/service/AfterSaleAttachmentService.java) · [上传配置](../apps/api/src/main/resources/application.yml) |
| 初始化管理员 | 服务支持通过部署参数初始化管理员，线上未设置初始化用户名。日常改密和启停走管理员业务入口。[初始化逻辑](../apps/api/src/main/java/com/myshop/config/BootstrapAdminRunner.java) |
| Android 壳的默认主站 | 默认授权站点是 `mc.mc520.top`，打包时可用 `authorityOrigin` 指定。如日后迁移主域名，需要同时核对 Android 打包参数和服务端站点配置。[Android 构建配置](../apps/android/app/build.gradle.kts) · [App 壳服务](../apps/api/src/main/java/com/myshop/service/AppShellService.java) |

## 没有菜单，仍在运行

服务有 10 处定时任务。按代码默认周期，商品订单过期扫描、自动发货重试、分站收益结算重试和供应商同步检查每 60 秒运行；供应商采购恢复、售后恢复、商品变更通知每 30 秒运行；会话清理和视频上传恢复每小时运行；备份导入会话每 10 秒检查过期情况，导入会话有效期为 15 分钟。实际处理取决于各任务是否有待办。[订单与发货](../apps/api/src/main/java/com/myshop/service/impl/AutoFulfillmentServiceImpl.java) · [分站结算](../apps/api/src/main/java/com/myshop/service/impl/SubsiteSettlementService.java) · [供应商任务](../apps/api/src/main/java/com/myshop/supplier) · [视频任务](../apps/api/src/main/java/com/myshop/service/TusVideoService.java) · [导入清理](../apps/api/src/main/java/com/myshop/backup/BackupImports.java)

支付及供应商回调由第三方发起，App 壳通过原生桥接访问资源，部署、回滚和应急镜像导出有命令行或手动工作流入口。商城底部导航仍有真实渲染入口，使用本地维护的图形库；库中的动态挂载方法和调试接口有独立调用方式。这些代码均保留。其他部署参数的用途和键名见配置样例，其中包括来源 IP 识别、监控、媒体存储和邮件配置。[商城入口](../apps/web/app/(store)/store-shell-client.tsx) · [图形库](../apps/web/lib/vendor/liquid-glass/README.md) · [部署参数样例](../.env.example) · [正式发布入口](../scripts/release-production.sh)

## 本次实际删除

- 前端移除了无引用的抽屉和分隔线组件、分隔线直接依赖、未使用的侧栏与菜单部件、动画预设、旧页头与提示样式，以及 111 个中英文翻译键。保留了同一组件文件中还有页面使用的导出和动态错误翻译。
- 请求层移除了 5 个无调用的浏览器 API 封装、重复的服务端读取别名和失去使用者的响应类型。服务端对外路由保持可用。
- Java 层移除了 25 个没有调用的内部方法声明，包括 21 个仓储声明和 4 个辅助方法。引用核对覆盖主源码、测试和已编译类；数据库迁移、动态查询入口、支付与供应商协议均保留。
- 针对图形库，只清除了编译器报告且确认无读取的局部计算、字段和导入。浏览器回归脚本同步修正了过期模拟数据，覆盖空公告列表和订单明细，保留原有业务断言。
- 删除了旧消息中心截图移除后留下的独立说明，清理了可重新生成的项目构建、编译缓存和空测试目录。历史签名 APK，以及 11 月 24 日购买面板与导航故障的对照录像、图片、性能记录和复现脚本，属于现存交付或验收记录，继续保留。

## 第一轮清理验证记录

| 范围 | 结果 |
| --- | --- |
| 后端 | 126 份测试套件报告合计 946 个用例，全部通过，跳过 0 个。数据库集成测试使用独立 PostgreSQL 16 测试库。图片压缩与上传的 19 个用例在 Ubuntu 24.04 使用生产镜像相同的媒体工具和色彩配置包复核，并按用例名称与本地报告去重。API 可执行 JAR 打包成功。 |
| 前端 | 266 个逻辑测试全部通过。ESLint、TypeScript、Next.js 生产构建和冻结依赖锁检查通过。 |
| 浏览器 | Chromium 通过 8 组本地回归，分别覆盖商城导航、购买面板、商品图片查看、支付恢复、供应商订单、供应商售后、后台订单确认和 App 壳视口适配。支付与供应商使用模拟数据。 |
| 线上与设备 | 生产仅核对既有版本、迁移和配置。此次修改留在本地工作区，未在线上创建订单、退款或发送消息。Android 视口验证使用 Chromium 模拟，本轮未做 Android 真机验收。 |

## 第二轮下线验证记录

本轮在本地 PostgreSQL 16 执行 V77，另用已标记订单验证迁移会中止，取消标记后可成功迁移。19 个受影响后端测试套件共 335 项通过，跳过 0 项，覆盖会话、风控设置、真实订单履约、供应商采购、分站、客服售后、并发与备份恢复。前端 266 个逻辑测试、类型检查、lint 和生产构建通过；Chromium 验证了手机和桌面的后台订单确认。变更尚未部署。
