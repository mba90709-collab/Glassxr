package com.glassxr.app

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class AmbientAudioEngine {
    val trackNames = listOf(
        "Mount Hood Rain",
        "Bora Bora Ocean",
        "Deep Space Pad",
        "Zen Focus Chimes"
    )

    @Volatile
    var currentTrack = 0
    @Volatile
    var isPlaying = false
        private set

    private var worker: Thread? = null
    private var track: AudioTrack? = null

    fun togglePlay() {
        if (isPlaying) stop() else start()
    }

    fun nextTrack() {
        currentTrack = (currentTrack + 1) % trackNames.size
    }

    fun prevTrack() {
        currentTrack = (currentTrack - 1 + trackNames.size) % trackNames.size
    }

    fun start() {
        if (isPlaying) return
        isPlaying = true
        worker = Thread {
            val sampleRate = 22050
            val bufSamples = 1024
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(bufSamples * 2)

            val at = try {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            } catch (_: Throwable) {
                isPlaying = false
                return@Thread
            }

            track = at
            try {
                at.play()
                val pcm = ShortArray(bufSamples)
                val rnd = Random(7)
                var lp = 0f
                var phase1 = 0.0
                var phase2 = 0.0
                var lfo = 0.0

                while (isPlaying) {
                    val mode = currentTrack
                    for (i in 0 until bufSamples) {
                        lfo += 2.0 * PI * 0.14 / sampleRate
                        val waveEnv = (0.5 + 0.5 * sin(lfo)).toFloat()
                        val sample: Float = when (mode) {
                            0 -> { // Mount Hood Rain (soft filtered pink-ish noise)
                                val white = rnd.nextFloat() * 2f - 1f
                                lp = lp * 0.86f + white * 0.14f
                                lp * 0.35f
                            }
                            1 -> { // Bora Bora Ocean (slow rolling surf)
                                val white = rnd.nextFloat() * 2f - 1f
                                lp = lp * 0.93f + white * 0.07f
                                lp * (0.12f + 0.45f * waveEnv)
                            }
                            2 -> { // Deep Space Pad (warm harmonic chord)
                                phase1 += 2.0 * PI * 110.0 / sampleRate
                                phase2 += 2.0 * PI * 164.81 / sampleRate
                                ((sin(phase1) * 0.55 + sin(phase2) * 0.35) * (0.20 + 0.08 * waveEnv)).toFloat()
                            }
                            else -> { // Zen Focus Chimes
                                phase1 += 2.0 * PI * 261.63 / sampleRate
                                phase2 += 2.0 * PI * 392.00 / sampleRate
                                ((sin(phase1) * 0.45 + sin(phase2) * 0.30) * (0.15 + 0.15 * waveEnv)).toFloat()
                            }
                        }
                        val v = (sample.coerceIn(-0.95f, 0.95f) * 32767f).toInt().toShort()
                        pcm[i] = v
                    }
                    at.write(pcm, 0, bufSamples)
                }
            } catch (_: Throwable) {
            } finally {
                try { at.stop() } catch (_: Throwable) {}
                try { at.release() } catch (_: Throwable) {}
                track = null
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        isPlaying = false
        worker = null
    }
}
