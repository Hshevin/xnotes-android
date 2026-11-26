@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.xnotes.zotero

import kotlinx.cinterop.*
import okio.*
import platform.CoreFoundation.*
import platform.Foundation.*
import platform.Security.*
import platform.darwin.NSObject

private fun networkError(): Nothing = throw ZoteroException(ZoteroFailure.NETWORK)

/** Synchronous client API; run on an IO worker. NSURLSession invokes delegates on its own queue. */
class UrlSessionZoteroHttp : ZoteroHttp {
    override fun get(url: String, headers: Map<String, String>): ZoteroResponse {
        validateHttps(url)
        val request = NSMutableURLRequest.requestWithURL(NSURL.URLWithString(url) ?: networkError())
        headers.forEach { (key, value) -> request.setValue(value, forHTTPHeaderField = key) }
        val config = NSURLSessionConfiguration.ephemeralSessionConfiguration.apply {
            timeoutIntervalForRequest = 20.0
            timeoutIntervalForResource = 60.0
            HTTPCookieStorage = null
            URLCredentialStorage = null
        }
        val delegate = ResponseStream()
        val session = NSURLSession.sessionWithConfiguration(config, delegate, null)
        try {
            session.dataTaskWithRequest(request).resume()
            val response = delegate.headers()
            val fields = response.allHeaderFields.entries.associate { it.key.toString().lowercase() to listOf(it.value.toString()) }
            return ZoteroResponse(response.statusCode.toInt(), fields, delegate.source.buffer()) {
                delegate.source.close()
                session.invalidateAndCancel()
            }
        } catch (failure: Throwable) {
            delegate.source.close()
            session.invalidateAndCancel()
            throw failure
        }
    }
}

/** The serial delegate queue waits for the reader before delivering a second chunk. */
private class ResponseStream : NSObject(), NSURLSessionDataDelegateProtocol {
    private val condition = NSCondition()
    private val pending = Buffer()
    private var response: NSHTTPURLResponse? = null
    private var finished = false
    private var failed = false
    private var closed = false

    private inline fun <T> locked(block: () -> T): T {
        condition.lock()
        try { return block() } finally { condition.unlock() }
    }

    fun headers(): NSHTTPURLResponse = locked {
        while (response == null && !finished) condition.wait()
        response ?: networkError()
    }

    override fun URLSession(session: NSURLSession, task: NSURLSessionTask,
                            willPerformHTTPRedirection: NSHTTPURLResponse, newRequest: NSURLRequest,
                            completionHandler: (NSURLRequest?) -> Unit) {
        completionHandler(null)
    }

    override fun URLSession(session: NSURLSession, dataTask: NSURLSessionDataTask, didReceiveResponse: NSURLResponse,
                            completionHandler: (NSURLSessionResponseDisposition) -> Unit) {
        locked {
            response = didReceiveResponse as? NSHTTPURLResponse
            condition.broadcast()
        }
        completionHandler(if (response != null) NSURLSessionResponseAllow else NSURLSessionResponseCancel)
    }

    override fun URLSession(session: NSURLSession, dataTask: NSURLSessionDataTask, didReceiveData: NSData) {
        locked {
            while (pending.size > 0 && !closed) condition.wait()
            if (closed || didReceiveData.length == 0uL) return
            val bytes = didReceiveData.bytes!!.reinterpret<ByteVar>().readBytes(didReceiveData.length.toInt())
            pending.write(bytes)
            condition.broadcast()
        }
    }

    override fun URLSession(session: NSURLSession, task: NSURLSessionTask, didCompleteWithError: NSError?) {
        locked {
            failed = didCompleteWithError != null
            finished = true
            condition.broadcast()
        }
    }

    val source = object : Source {
        override fun read(sink: Buffer, byteCount: Long): Long = locked {
            require(byteCount >= 0)
            if (byteCount == 0L) return@locked 0L
            while (pending.size == 0L && !finished && !closed) condition.wait()
            if (closed || failed) networkError()
            pending.read(sink, byteCount).also { condition.broadcast() }
        }
        override fun timeout() = Timeout.NONE
        override fun close() = locked {
            closed = true
            pending.clear()
            condition.broadcast()
        }
    }
}

/** CF copies/retains every inserted key and value through the CFType callbacks. */
private inline fun <R> dictionary(use: (CFMutableDictionaryRef) -> R): R {
    val dict = checkNotNull(CFDictionaryCreateMutable(null, 0, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr))
    try { return use(dict) } finally { CFRelease(dict) }
}

private fun CFMutableDictionaryRef.putObject(key: CFStringRef?, value: Any) {
    val retained = checkNotNull(CFBridgingRetain(value))
    try { CFDictionarySetValue(this, key, retained) } finally { CFRelease(retained) }
}

class IosZoteroConfigStore(private val service: String = "com.xnotes.ipad.zotero", private val account: String = "default") {
    private fun <T> item(block: (CFMutableDictionaryRef) -> T) = dictionary { query ->
        CFDictionarySetValue(query, kSecClass, kSecClassGenericPassword)
        query.putObject(kSecAttrService, service)
        query.putObject(kSecAttrAccount, account)
        block(query)
    }

    fun load(): ZoteroConfig? = item { query ->
        CFDictionarySetValue(query, kSecReturnData, kCFBooleanTrue)
        memScoped {
            val result = alloc<CFTypeRefVar>()
            if (SecItemCopyMatching(query, result.ptr) != errSecSuccess) return@memScoped null
            val data = CFBridgingRelease(result.value) as? NSData ?: return@memScoped null
            runCatching {
                val bytes = data.bytes!!.reinterpret<ByteVar>().readBytes(data.length.toInt())
                ZoteroConfigCodec.decode(bytes.decodeToString(throwOnInvalidSequence = true))
            }.getOrNull()
        }
    }

    fun save(config: ZoteroConfig) = saveBytes(ZoteroConfigCodec.encode(config).encodeToByteArray())

    internal fun saveBytes(bytes: ByteArray) {
        val data = bytes.usePinned { NSData.create(bytes = if (bytes.isEmpty()) null else it.addressOf(0), length = bytes.size.convert()) }
        item { query ->
            dictionary { changes ->
                changes.putObject(kSecValueData, data)
                CFDictionarySetValue(changes, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
                var status = SecItemUpdate(query, changes)
                if (status == errSecItemNotFound) {
                    query.putObject(kSecValueData, data)
                    CFDictionarySetValue(query, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
                    status = SecItemAdd(query, null)
                }
                check(status == errSecSuccess) { "Keychain update failed ($status)" }
            }
        }
    }

    fun clear() = item {
        val status = SecItemDelete(it)
        check(status == errSecSuccess || status == errSecItemNotFound) { "Keychain deletion failed ($status)" }
    }
}
