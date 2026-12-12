package org.bible.reading.tts

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtProvider
import ai.onnxruntime.OrtSession
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.net.InetAddress
import java.net.Socket

/**
 * Isolated child-JVM worker entrypoint for Kokoro ONNX Runtime inference.
 *
 * Intentionally avoids Compose, coroutines, or KokoroManager references so the child JVM
 * only needs this class output/JAR, kotlin-stdlib, and the runtime-downloaded ONNX Runtime JAR.
 */
object KokoroOrtWorker {
    const val CMD_SHUTDOWN: Byte = 0
    const val CMD_INFER: Byte = 1

    const val STATUS_OK: Byte = 0
    const val STATUS_ERROR: Byte = 1

    @JvmStatic
    fun main(args: Array<String>) {
        var modelPath: String? = null
        var port = -1
        var useCuda = false

        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "--model" -> {
                    modelPath = args.getOrNull(++i)
                }
                "--port" -> {
                    port = args.getOrNull(++i)?.toIntOrNull() ?: -1
                }
                "--cuda" -> {
                    useCuda = true
                }
            }
            i++
        }

        if (modelPath.isNullOrBlank() || port <= 0) {
            System.err.println("KokoroOrtWorker requires --model <path> and --port <port>")
            System.exit(2)
            return
        }

        preloadLibStdCppOnLinux()

        Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
            socket.tcpNoDelay = true
            val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
            val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))

            var env: OrtEnvironment? = null
            var session: OrtSession? = null
            var tokenInputName = "tokens"
            var styleInputName = "style"
            var speedInputName = "speed"

            try {
                env = OrtEnvironment.getEnvironment()
                val opts = OrtSession.SessionOptions().apply {
                    val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
                    setIntraOpNumThreads(threads)
                    setInterOpNumThreads(1)
                    addConfigEntry("session.disable_cpu_mem_arena", "1")
                    if (useCuda && OrtProvider.CUDA in OrtEnvironment.getAvailableProviders()) {
                        try {
                            addCUDA(0)
                        } catch (t: Throwable) {
                            System.err.println("KokoroOrtWorker: CUDA requested but unavailable (${t.message}); falling back to CPU.")
                        }
                    }
                }
                session = env.createSession(modelPath, opts)
                val inputs = session.inputNames
                tokenInputName = when {
                    "tokens" in inputs -> "tokens"
                    "input_ids" in inputs -> "input_ids"
                    else -> inputs.firstOrNull() ?: "tokens"
                }
                styleInputName = if ("style" in inputs) "style" else "style"
                speedInputName = if ("speed" in inputs) "speed" else "speed"

                output.writeByte(STATUS_OK.toInt())
                output.flush()
            } catch (t: Throwable) {
                runCatching { session?.close() }
                output.writeByte(STATUS_ERROR.toInt())
                output.writeUTF(t.message ?: t.javaClass.simpleName)
                output.flush()
                return
            }

            try {
                while (true) {
                    val cmd = try {
                        input.readByte()
                    } catch (_: EOFException) {
                        break
                    }
                    when (cmd) {
                        CMD_SHUTDOWN -> break
                        CMD_INFER -> {
                            val tokenCount = input.readInt()
                            val paddedTokens = LongArray(tokenCount)
                            for (tIdx in 0 until tokenCount) {
                                paddedTokens[tIdx] = input.readLong()
                            }
                            val styleCount = input.readInt()
                            val style = FloatArray(styleCount)
                            for (sIdx in 0 until styleCount) {
                                style[sIdx] = input.readFloat()
                            }
                            val speed = input.readFloat()

                            try {
                                val samples = runInference(
                                    env = env!!,
                                    session = session,
                                    tokenInputName = tokenInputName,
                                    styleInputName = styleInputName,
                                    speedInputName = speedInputName,
                                    paddedTokens = paddedTokens,
                                    style = style,
                                    speed = speed
                                )
                                output.writeByte(STATUS_OK.toInt())
                                output.writeInt(samples.size)
                                for (sample in samples) {
                                    output.writeFloat(sample)
                                }
                                output.flush()
                            } catch (t: Throwable) {
                                output.writeByte(STATUS_ERROR.toInt())
                                output.writeUTF(t.message ?: t.javaClass.simpleName)
                                output.flush()
                            }
                        }
                        else -> {
                            output.writeByte(STATUS_ERROR.toInt())
                            output.writeUTF("Unknown KokoroOrtWorker command: $cmd")
                            output.flush()
                            break
                        }
                    }
                }
            } finally {
                runCatching { session.close() }
            }
        }
    }

    private fun runInference(
        env: OrtEnvironment,
        session: OrtSession,
        tokenInputName: String,
        styleInputName: String,
        speedInputName: String,
        paddedTokens: LongArray,
        style: FloatArray,
        speed: Float
    ): FloatArray {
        OnnxTensor.createTensor(env, arrayOf(paddedTokens)).use { tokensTensor ->
            OnnxTensor.createTensor(env, arrayOf(style)).use { styleTensor ->
                OnnxTensor.createTensor(env, floatArrayOf(speed)).use { speedTensor ->
                    val inputs = mapOf(
                        tokenInputName to tokensTensor,
                        styleInputName to styleTensor,
                        speedInputName to speedTensor
                    )
                    session.run(inputs).use { results ->
                        return extractFloatSamples(results[0].value)
                    }
                }
            }
        }
    }

    private fun extractFloatSamples(value: Any?): FloatArray {
        return when (value) {
            is FloatArray -> value
            is Array<*> -> {
                val first = value.firstOrNull()
                if (first is FloatArray) first else FloatArray(0)
            }
            else -> throw IllegalStateException("Unexpected Kokoro ONNX output type: ${value?.javaClass}")
        }
    }

    private fun preloadLibStdCppOnLinux() {
        if (!System.getProperty("os.name").lowercase().contains("linux")) return
        val candidates = listOf(
            "/lib/x86_64-linux-gnu/libstdc++.so.6",
            "/usr/lib/x86_64-linux-gnu/libstdc++.so.6",
            "/usr/lib64/libstdc++.so.6",
            "/usr/lib/aarch64-linux-gnu/libstdc++.so.6"
        )
        val stdcpp = candidates.firstOrNull { File(it).exists() } ?: return
        runCatching { System.load(stdcpp) }
    }
}
