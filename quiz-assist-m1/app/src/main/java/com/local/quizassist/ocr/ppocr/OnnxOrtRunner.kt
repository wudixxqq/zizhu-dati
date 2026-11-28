package com.local.quizassist.ocr.ppocr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * [OrtRunner] 的 ONNX Runtime 实现。
 *
 * 依赖官方 `com.microsoft.onnxruntime:onnxruntime-android`（Android）
 * 或 `com.microsoft.onnxruntime:onnxruntime`（JVM 测试），两者 API 相同。
 * 会话创建一次、多次复用；run 加锁保证线程安全（主循环可能并发触发）。
 *
 * 性能要点（真机踩坑）：`createTensor(env, FloatBuffer.wrap(heap), shape)`
 * 的 Java 堆缓冲拷贝路径在本机对 8MB 输入耗时 15.8s（与大小严格成正比），
 * 而 direct buffer 仅 0.6s。因此输入缓冲改为**常驻 direct FloatBuffer**：
 * 首次按峰值容量分配，后续复用（position 归零重写），彻底消除每帧拷贝。
 */
class OnnxOrtRunner private constructor(
    private val env: OrtEnvironment,
    private val session: OrtSession,
    private val inputName: String,
    private val outputName: String,
    override val fixedInputWidth: Int?
) : OrtRunner {

    companion object {
        /**
         * @param modelBytes ONNX 模型字节（assets 读出；ORT 从内存加载，规避 Android 15 的 16KB mmap 对齐问题）
         * @param intraOpThreads 单算子线程数：移动端 4 为速度/功耗平衡点（见 docs/ocr-engine-comparison.md）
         */
        fun create(modelBytes: ByteArray, intraOpThreads: Int = 4, useXnnpack: Boolean = false): OnnxOrtRunner {
            val env = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(intraOpThreads)
                setInterOpNumThreads(1)
                if (useXnnpack) {
                    runCatching { addXnnpack(emptyMap()) }
                }
            }
            val session = try {
                env.createSession(modelBytes, opts)
            } finally {
                opts.close()
            }
            val inputName = session.inputNames.first()
            val outputName = session.outputNames.first()
            val shape = (session.inputInfo.getValue(inputName).info as TensorInfo).shape
            val fixedW = if (shape.size == 4 && shape[3] > 0) shape[3].toInt() else null
            return OnnxOrtRunner(env, session, inputName, outputName, fixedW)
        }
    }

    private val lock = ReentrantLock()
    private var buf: FloatBuffer? = null

    override fun run(input: FloatArray, h: Int, w: Int): Pair<IntArray, FloatArray> =
        runFilled(input.size, longArrayOf(1, 3, h.toLong(), w.toLong())) { it.put(input) }

    /** 常驻 direct buffer + 指定形状执行一次；fill 负责把数据按顺序写入缓冲 */
    private fun runFilled(need: Int, shape: LongArray, fill: (FloatBuffer) -> Unit): Pair<IntArray, FloatArray> = lock.withLock {
        var b = buf
        if (b == null || b.capacity() < need) {
            // 旧缓冲交给 GC 的 Cleaner 释放（direct buffer 无需显式 free）
            b = java.nio.ByteBuffer.allocateDirect(need * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
            buf = b
        }
        val fb: FloatBuffer = b!!
        fb.clear()
        fill(fb)
        fb.flip() // position=0, limit=need：ORT 要求缓冲剩余量与张量元素数严格一致
        val tensor = OnnxTensor.createTensor(env, fb, shape)
        try {
            session.run(mapOf(inputName to tensor)).use { result ->
                val out = result[0] as OnnxTensor
                val outShape = (out.info as TensorInfo).shape
                val dims = IntArray(outShape.size) { outShape[it].toInt() }
                val total = outShape.fold(1L) { acc, d -> acc * d }.toInt()
                val data = FloatArray(total)
                val ob = out.floatBuffer
                ob.get(data)
                return@use dims to data
            }
        } finally {
            tensor.close()
        }
    }

    override fun close() {
        lock.withLock {
            buf = null // direct buffer 由 GC Cleaner 释放
            session.close()
        }
    }
}
