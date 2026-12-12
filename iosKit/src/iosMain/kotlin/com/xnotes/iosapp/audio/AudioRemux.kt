@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.xnotes.iosapp.audio

import kotlinx.cinterop.*
import okio.Path
import platform.AudioToolbox.*
import platform.CoreAudioTypes.AudioStreamBasicDescription
import platform.CoreAudioTypes.AudioStreamPacketDescription
import platform.CoreAudioTypes.kAudioFormatMPEG4AAC
import platform.CoreFoundation.CFRelease
import platform.Foundation.CFBridgingRetain

/** Move the compressed packets and decoder configuration into an indexed M4A without encoding. */
internal fun remux(adts: Path, out: Path): Int? = memScoped {
    val input = alloc<AudioFileIDVar>()
    val src = checkNotNull(CFBridgingRetain(adts.audioUrl()))
    try {
        if (AudioFileOpenURL(src.reinterpret(), kAudioFileReadPermission, kAudioFileAAC_ADTSType, input.ptr) != 0) return null
    } finally { CFRelease(src) }
    try {
        val format = alloc<AudioStreamBasicDescription>()
        val size = alloc<UIntVar>()
        size.value = sizeOf<AudioStreamBasicDescription>().toUInt()
        if (AudioFileGetProperty(input.value, kAudioFilePropertyDataFormat, size.ptr, format.ptr) != 0 ||
            format.mFormatID != kAudioFormatMPEG4AAC) return null
        val output = alloc<AudioFileIDVar>()
        val dst = checkNotNull(CFBridgingRetain(out.audioUrl()))
        try {
            if (AudioFileCreateWithURL(dst.reinterpret(), kAudioFileM4AType, format.ptr, 0u, output.ptr) != 0) return null
        } finally { CFRelease(dst) }
        try {
            if (AudioFileGetPropertyInfo(input.value, kAudioFilePropertyMagicCookieData, size.ptr, null) == 0 &&
                size.value > 0u) {
                if (size.value > 65536u) return null
                val cookie = allocArray<ByteVar>(size.value.toInt())
                if (AudioFileGetProperty(input.value, kAudioFilePropertyMagicCookieData, size.ptr, cookie) != 0 ||
                    AudioFileSetProperty(output.value, kAudioFilePropertyMagicCookieData, size.value, cookie) != 0) return null
            }
            val packets = allocArray<AudioStreamPacketDescription>(256)
            val data = allocArray<ByteVar>(256 * 1024)
            val count = alloc<UIntVar>()
            var offset = 0L
            while (true) {
                count.value = 256u
                size.value = 256u * 1024u
                val status = AudioFileReadPacketData(input.value, false, size.ptr, packets, offset, count.ptr, data)
                if (status != 0 && status != kAudioFileEndOfFileError) return null
                val read = count.value
                if (read == 0u) break
                if (AudioFileWritePackets(output.value, false, size.value, packets, offset, count.ptr, data) != 0 ||
                    count.value != read) return null
                offset += read.toLong()
                if (status == kAudioFileEndOfFileError) break
            }
            if (offset == 0L) return null
        } finally {
            check(AudioFileClose(output.value) == 0)
        }
    } finally { AudioFileClose(input.value) }
    AudioFiles.duration(out)
}
