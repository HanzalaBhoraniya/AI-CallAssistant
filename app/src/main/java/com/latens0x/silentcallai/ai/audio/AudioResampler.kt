package com.latens0x.silentcallai.ai.audio

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.roundToInt

object AudioResampler {

    fun resample(input: FloatArray, fromRate: Int, toRate: Int): FloatArray {
        if (input.isEmpty() || fromRate <= 0 || toRate <= 0 || fromRate == toRate) {
            return input
        }
        val ratio = fromRate.toDouble() / toRate.toDouble()
        val outputLength = ((input.size.toDouble() / ratio).roundToInt()).coerceAtLeast(1)
        val output = FloatArray(outputLength)
        val lastIndex = input.size - 1
        for (i in 0 until outputLength) {
            val srcPos = i * ratio
            val idx0 = srcPos.toInt().coerceIn(0, lastIndex)
            val idx1 = (idx0 + 1).coerceIn(0, lastIndex)
            val frac = (srcPos - idx0).toFloat()
            output[i] = input[idx0] + (input[idx1] - input[idx0]) * frac
        }
        return output
    }

    fun pcm16BytesToFloat(bytes: ByteArray, length: Int = bytes.size): FloatArray {
        val sampleCount = length / 2
        val out = FloatArray(sampleCount)
        val buf = ByteBuffer.wrap(bytes, 0, sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sampleCount) {
            out[i] = (buf.short / 32768.0f).coerceIn(-1.0f, 1.0f)
        }
        return out
    }

    fun floatToPcm16Bytes(samples: FloatArray): ByteArray {
        val buf = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) {
            val clamped = (s * 32767.0f).roundToInt().coerceIn(-32768, 32767).toShort()
            buf.putShort(clamped)
        }
        return buf.array()
    }

    fun writeWavFile(file: File, samples: FloatArray, sampleRate: Int) {
        file.parentFile?.mkdirs()
        val pcmBytes = floatToPcm16Bytes(samples)
        val totalAudioLen = pcmBytes.size
        val totalDataLen = totalAudioLen + 36
        val byteRate = sampleRate * 2 // 16-bit mono

        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(totalDataLen)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM chunk size
            putShort(1) // PCM format
            putShort(1) // Mono
            putInt(sampleRate)
            putInt(byteRate)
            putShort(2) // Block align
            putShort(16) // Bits per sample
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(totalAudioLen)
        }.array()

        FileOutputStream(file).use { fos ->
            fos.write(header)
            fos.write(pcmBytes)
            fos.flush()
        }
    }

    fun readWavSampleRate(file: File, fallbackRate: Int = 16000): Int {
        if (!file.exists() || file.length() < 44L) return fallbackRate
        return try {
            FileInputStream(file).use { fis ->
                val header = ByteArray(44)
                if (fis.read(header) < 28) return fallbackRate
                val rate = ByteBuffer.wrap(header, 24, 4).order(ByteOrder.LITTLE_ENDIAN).int
                if (rate in 8000..48000) rate else fallbackRate
            }
        } catch (_: Exception) {
            fallbackRate
        }
    }

    fun ensureSilentWavFile(file: File, durationMs: Int = 500, sampleRate: Int = 16000): File {
        if (!file.exists() || file.length() < 44L) {
            val sampleCount = (sampleRate * durationMs) / 1000
            writeWavFile(file, FloatArray(sampleCount), sampleRate)
        }
        return file
    }

    fun concatFloatChunks(chunks: List<FloatArray>): FloatArray {
        val totalSize = chunks.sumOf { it.size }
        val result = FloatArray(totalSize)
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(result, offset)
            offset += chunk.size
        }
        return result
    }

    fun toMonoPcm16ByteArray(samples: FloatArray): ByteArray {
        val out = ByteArrayOutputStream(samples.size * 2)
        out.write(floatToPcm16Bytes(samples))
        return out.toByteArray()
    }
}

/**
 * Thread-safe outbound PCM ring buffer supporting fast barge-in clearing.
 */
class PcmRingBuffer(private val capacitySamples: Int = 24000 * 30) {
    private val buffer = FloatArray(capacitySamples)
    private var readPos = 0
    private var writePos = 0
    private var count = 0
    private val lock = ReentrantLock()

    fun write(samples: FloatArray) {
        if (samples.isEmpty()) return
        lock.withLock {
            for (s in samples) {
                if (count == capacitySamples) {
                    // Overwrite oldest sample if full
                    readPos = (readPos + 1) % capacitySamples
                    count--
                }
                buffer[writePos] = s
                writePos = (writePos + 1) % capacitySamples
                count++
            }
        }
    }

    fun read(maxSamples: Int): FloatArray {
        if (maxSamples <= 0) return FloatArray(0)
        return lock.withLock {
            val toRead = minOf(maxSamples, count)
            val out = FloatArray(toRead)
            for (i in 0 until toRead) {
                out[i] = buffer[readPos]
                readPos = (readPos + 1) % capacitySamples
            }
            count -= toRead
            out
        }
    }

    fun available(): Int = lock.withLock { count }

    fun clear() {
        lock.withLock {
            readPos = 0
            writePos = 0
            count = 0
        }
    }
}
