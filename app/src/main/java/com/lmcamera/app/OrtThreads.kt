package com.lmcamera.app

/**
 * ORT 会话线程口径的单一来源（B1 分发保障）。
 *
 * 历史上四处（M9Distill / M9OrtFallback / M9Perfect / Lm9Net）各自硬写 8 线程。
 * 8 线程只在核心数足够时才有意义，4 核机上属于超订：线程池互相抢占、上下文切换变多，
 * 实测常比 4 线程更慢。所以统一收敛到 min(4, cores)。
 *
 * 线程亲和性批（2026-12-01）：口径真源移交 [CpuAffinity.intraOpThreads]——
 * 拓扑探测成功 = 大核数（上限 8，配合 CpuAffinity.bind 绑核）；
 * 探测失败或 mode=0 = 完全旧行为 min(4, cores)。
 */
internal object OrtThreads {

    /** IntraOp 线程上限（旧口径参考值，真口径见 CpuAffinity）。 */
    const val MAX = 4

    /** 实际使用的 IntraOp 线程数（至少 1）。 */
    fun pick(): Int = CpuAffinity.intraOpThreads()
}
