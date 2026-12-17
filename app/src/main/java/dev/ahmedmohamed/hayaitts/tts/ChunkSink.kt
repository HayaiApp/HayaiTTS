package dev.ahmedmohamed.hayaitts.tts

import android.util.Log
import java.util.concurrent.BlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Receives audio chunks from sherpa-onnx's native synthesiser.
 *
 * sherpa-onnx looks the callback up by JVM signature:
 * `invoke([F)Ljava/lang/Integer;` (a Kotlin `Function1<FloatArray, Int>` with a
 * boxed return). R8 strips the specialised bridge from SAM-converted lambdas in
 * release builds, which makes the native lookup abort the process with
 * `NoSuchMethodError`. An explicit class plus the keep rules in
 * proguard-rules.pro preserves the method.
 *
 * The callback only enqueues chunks: sherpa-onnx invokes it on a native worker
 * thread, where the Android `SynthesisCallback` must not be touched. A separate
 * writer thread owns every callback call.
 */
class ChunkSink(
    private val queue: BlockingQueue<FloatArray>,
    private val stopped: AtomicBoolean,
) : (FloatArray) -> Int {
    @Volatile
    var chunkCount = 0
        private set

    override fun invoke(samples: FloatArray): Int {
        if (stopped.get()) return 0
        chunkCount++
        if (chunkCount == 1) {
            Log.i("HayaiTtsChunks", "first chunk: ${samples.size} samples (~${samples.size / 24}ms)")
        }
        return try {
            queue.put(samples)
            1
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            0
        }
    }
}
