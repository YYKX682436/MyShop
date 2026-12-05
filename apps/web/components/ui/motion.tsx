"use client"

import type { ReactNode } from "react"
import { MotionConfig, motion } from "motion/react"

const motionTokens = {
  micro: { duration: 0.14, ease: "easeOut" as const },
  reveal: { duration: 0.28, ease: "easeOut" as const },
}

export function MotionProvider({ children }: { children: ReactNode }) {
  return (
    <MotionConfig reducedMotion="user" transition={motionTokens.micro}>
      {children}
    </MotionConfig>
  )
}

export function Stagger({
  children,
  className,
  id,
  delayChildren = 0,
  staggerChildren = 0.02,
}: {
  children: ReactNode
  className?: string
  id?: string
  delayChildren?: number
  staggerChildren?: number
}) {
  return (
    <motion.div
      className={className}
      id={id}
      initial="hidden"
      animate="show"
      variants={{
        hidden: {},
        show: { transition: { delayChildren, staggerChildren } },
      }}
    >
      {children}
    </motion.div>
  )
}

export function StaggerItem({ children, className }: { children: ReactNode; className?: string }) {
  return (
    <motion.div
      className={className}
      variants={{ hidden: { opacity: 0, y: 4 }, show: { opacity: 1, y: 0 } }}
      transition={motionTokens.reveal}
    >
      {children}
    </motion.div>
  )
}
