package com.xnotes.nativelibs

import com.xnotes.nativelibs.interop.xn_available_memory
import kotlinx.cinterop.ExperimentalForeignApi

@OptIn(ExperimentalForeignApi::class)
fun availableProcessMemory(): Long = xn_available_memory().toLong()
