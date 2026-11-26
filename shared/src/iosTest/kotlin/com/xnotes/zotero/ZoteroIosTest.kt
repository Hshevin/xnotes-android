package com.xnotes.zotero

import com.xnotes.kio.Uuids
import kotlin.test.*

class ZoteroIosTest {
    @Test fun keychainInsertUpdateReadCorruptAndClear() {
        val service = "com.xnotes.test." + Uuids.random()
        val store = IosZoteroConfigStore(service)
        val config = ZoteroConfig("one", 42, "研究员", ZoteroWebDav("https://dav.example", "user", "pass"))
        try {
            assertNull(store.load())
            store.save(config)
            assertEquals(config, IosZoteroConfigStore(service).load())
            store.save(config.copy(apiKey = "two"))
            assertEquals("two", store.load()?.apiKey)
            store.saveBytes("broken".encodeToByteArray())
            assertNull(store.load())
            store.save(config)
            store.clear()
            assertNull(store.load())
        } finally { store.clear() }
    }
}
