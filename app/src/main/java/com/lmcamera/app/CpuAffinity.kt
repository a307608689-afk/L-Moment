package com.lmcamera.app

import android.util.Log
import java.io.File

/**
 * CPU 大核亲和性（线程提速批）。
 *
 * 旧口径：ORT IntraOp 一律 min(4, cores)，由系统调度器自由摊到大中小核——小核拖慢线程池
 * 的木桶效应，实际有效算力低于 4 个大核。本对象提供：
 *   1. 运行时拓扑探测（读 sysfs cpuinfo_max_freq 按频率聚类，>= 最高频率 3/4 记为大核），
 *      平台自适应（骁龙 1+5+2 / 2+6、天玑、麒麟、Tensor 全适用），失败回落旧口径；
 *   2. IntraOp 线程数口径：探测成功 = 大核数（上限 8），否则 = 旧口径 min(4, cores)；
 *   3. 推理段线程绑定：enter（sched_setaffinity 绑大核，返回旧掩码）/ restore（还原），
 *      在会话创建前绑定——ORT 的 IntraOp 线程池在 createSession 时由调用线程派生，
 *      子线程继承亲和掩码，之后所有 session.run 都落在大核上。
 *
 * mode 由调用方设置（BatchTest 用 --es aff 0|1|2 做 A/B）：
 *   0 = 关闭（完全旧行为，A/B 基线）
 *   1 = 大核线程数 + 绑核（默认）
 *   2 = 大核线程数 + 不绑核（隔离「线程数」与「绑核」两个变量）
 *
 * 非静态注册 JNI：RawDecoder.cpuAffinityBind（cpp/RawDecoder.cpp，bionic sched.h）。
 */
object CpuAffinity {

    private const val TAG = "CPUAFF"

    /** 大核判定阈值：maxFreq 的比例（3/4 在骁龙/天玑/麒麟/Tensor 拓扑上均正确分层）。 */
    private const val BIG_RATIO_NUM = 3
    private const val BIG_RATIO_DEN = 4

    /** IntraOp 线程数上限（防极端拓扑超订）。 */
    private const val THREAD_CAP = 8

    /** 0=关 1=大核+绑核 2=大核不绑核。 */
    @Volatile
    var mode: Int = 1

    /** 大核判定阈值（maxFreq 的百分比）。BatchTest --ei bigthr 可覆盖做机制验证（如 90=仅 prime 双核）。 */
    @Volatile
    var bigRatioPct: Int = BIG_RATIO_NUM * 100 / BIG_RATIO_DEN

    /** 探测到的大核 CPU 编号（探测失败为空数组，即全回落）。 */
    val bigCores: IntArray by lazy { detectBigCores() }

    val bigCount: Int get() = bigCores.size

    /** 大核掩码（bit i = cpu i）。 */
    private val bigMask: Long by lazy {
        var m = 0L
        for (c in bigCores) {
            if (c in 0 until 64) m = m or (1L shl c)
        }
        m
    }

    /** ORT IntraOp 线程数口径（OrtThreads.pick 的真源）。 */
    fun intraOpThreads(): Int {
        val cores = try {
            Runtime.getRuntime().availableProcessors()
        } catch (_: Throwable) {
            2
        }
        if (mode > 0 && bigCount > 0) return bigCount.coerceIn(1, THREAD_CAP)
        return minOf(4, cores.coerceAtLeast(1))
    }

    // ---- 方案 A：单线程热段绑 prime 核 ----

    /**
     * prime 核（频率 ≥ 全局最高频率 97% 的核心，8 Elite = 2 个 4.32GHz；1+5+2 拓扑 = 1 个 prime）。
     * 探测失败为空数组，bindBest 直接空操作。
     */
    val primeCores: IntArray by lazy { detectPrimeCores() }

    val primeCount: Int get() = primeCores.size

    private val primeMask: Long by lazy {
        var m = 0L
        for (c in primeCores) {
            if (c in 0 until 64) m = m or (1L shl c)
        }
        m
    }

    /** 单线程热段绑 prime 开关（0=关，A/B 基线）。 */
    @Volatile
    var bestMode: Int = 1

    private var bestLogs = 0

    /**
     * 绑定当前线程到 prime 核（最高频核心）。用于**单线程**像素循环热段：
     * prime 与次档核心的频率差（8 Elite 4.32 vs 3.53GHz ≈ +22%）是架构白送的收益。
     * 返回旧掩码（>0 有效）；0 = 关闭；-1 = 失败。
     */
    @JvmStatic
    fun bindBest(): Long {
        if (bestMode != 1 || primeCount <= 0) return 0L
        return try {
            val saved = RawDecoder.cpuAffinityBind(primeMask)
            if (bestLogs < 3) {
                bestLogs++
                Log.i(TAG, "bindBest tid=${Thread.currentThread().id} mask=0x${primeMask.toString(16)} " +
                        "saved=0x${if (saved >= 0) saved.toString(16) else "FAIL($saved)"}")
            }
            saved
        } catch (_: Throwable) {
            -1L
        }
    }

    /** prime 探测（独立于 bigCores 的 75% 阈值，这里要求 ≥97%）。 */
    private fun detectPrimeCores(): IntArray {
        return try {
            val n = try {
                Runtime.getRuntime().availableProcessors()
            } catch (_: Throwable) {
                2
            }
            val freqs = IntArray(n) { -1 }
            for (i in 0 until n) {
                freqs[i] = try {
                    File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")
                        .readText().trim().toIntOrNull() ?: -1
                } catch (_: Throwable) {
                    -1
                }
            }
            val valid = freqs.filter { it > 0 }
            if (valid.size < n / 2) {
                Log.w(TAG, "prime 探测失败（有效 ${valid.size}/$n），bindBest 空操作")
                return IntArray(0)
            }
            val maxF = valid.max()
            val thr = maxF * 97 / 100
            val prime = freqs.withIndex().filter { it.value >= thr }.map { it.index }.toIntArray()
            Log.i(TAG, "prime: cores=$n maxFreq=${maxF}kHz thr=${thr}kHz primeCores=${prime.joinToString(",")}")
            prime
        } catch (t: Throwable) {
            Log.w(TAG, "prime 探测异常，bindBest 空操作", t)
            IntArray(0)
        }
    }

    /** bind 生效证据日志：每进程只打前 3 次（避免每帧刷屏），tid + 请求掩码 + 旧掩码。 */
    private var bindLogs = 0

    /**
     * 绑定当前线程到大核集合。返回旧掩码（>0 有效）；0 = 本模式不绑核；-1 = 绑核失败。
     * 在 ORT createSession 之前调用，线程池子线程继承掩码。
     */
    @JvmStatic
    fun bind(): Long {
        if (mode != 1 || bigCount <= 0) return 0L
        return try {
            val saved = RawDecoder.cpuAffinityBind(bigMask)
            if (bindLogs < 3) {
                bindLogs++
                Log.i(TAG, "bind tid=${Thread.currentThread().id} mask=0x${bigMask.toString(16)} " +
                        "saved=0x${if (saved >= 0) saved.toString(16) else "FAIL($saved)"}")
            }
            saved
        } catch (_: Throwable) {
            -1L
        }
    }

    /** 还原 enter 返回的旧掩码。 */
    @JvmStatic
    fun restore(saved: Long) {
        if (saved > 0L) {
            try {
                RawDecoder.cpuAffinityBind(saved)
            } catch (_: Throwable) {
            }
        }
    }

    /** 诊断串（BatchTest 汇总与日志用）。 */
    fun describe(): String {
        return "mode=$mode cores=${try { Runtime.getRuntime().availableProcessors() } catch (_: Throwable) { -1 }}" +
                " big=${bigCores.joinToString(",") { it.toString() }}" +
                " prime=${primeCores.joinToString(",") { it.toString() }}" +
                " threads=${intraOpThreads()} bind=${if (mode == 1 && bigCount > 0) "on" else "off"}" +
                " best=${if (bestMode == 1 && primeCount > 0) "on" else "off"}"
    }

    /** 探测失败判据：半数以上核心读不到频率。 */
    private fun detectBigCores(): IntArray {
        return try {
            val n = try {
                Runtime.getRuntime().availableProcessors()
            } catch (_: Throwable) {
                2
            }
            val freqs = IntArray(n) { -1 }
            for (i in 0 until n) {
                freqs[i] = try {
                    File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")
                        .readText().trim().toIntOrNull() ?: -1
                } catch (_: Throwable) {
                    -1
                }
            }
            val valid = freqs.filter { it > 0 }
            if (valid.size < n / 2) {
                Log.w(TAG, "拓扑探测失败（有效 ${valid.size}/$n），回落旧口径 min(4, cores)")
                return IntArray(0)
            }
            val maxF = valid.max()
            val thr = maxF * bigRatioPct / 100
            val big = freqs.withIndex().filter { it.value >= thr }.map { it.index }.toIntArray()
            Log.i(TAG, "拓扑: cores=$n maxFreq=${maxF}kHz thr=${thr}kHz bigCores=${big.joinToString(",")}")
            if (big.isEmpty()) {
                Log.w(TAG, "大核集为空（阈值异常），回落旧口径")
                return IntArray(0)
            }
            big
        } catch (t: Throwable) {
            Log.w(TAG, "拓扑探测异常，回落旧口径", t)
            IntArray(0)
        }
    }
}
