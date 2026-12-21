package com.aurorashelf.app.core

import org.json.JSONArray
import org.junit.Assert.assertTrue
import org.junit.Test

class AuroraCoreBridgeTest {
    @Test
    fun unifiedSourceRegistryIncludesAllNativeDomainsAndValidCatalogJson() {
        val all = UnifiedSourceRegistry.allSources()
        val domains = all.map { it.domain }.toSet()
        assertTrue("Must contain video sources", UnifiedSourceDomain.VIDEO in domains)
        assertTrue("Must contain comic sources", UnifiedSourceDomain.COMIC in domains)
        assertTrue("Must contain live sources", UnifiedSourceDomain.LIVE in domains)
        assertTrue("Must contain forum sources", UnifiedSourceDomain.FORUM in domains)

        assertTrue("Expected >= 10 native comic sources", all.count { it.domain == UnifiedSourceDomain.COMIC } >= 10)
        assertTrue("Expected >= 2 native live sources", all.count { it.domain == UnifiedSourceDomain.LIVE } >= 2)
        assertTrue("Expected >= 3 native forum sources", all.count { it.domain == UnifiedSourceDomain.FORUM } >= 3)

        val catalogJson = UnifiedSourceRegistry.catalogJsonForWorkRefs()
        val arr = JSONArray(catalogJson)
        assertTrue("Catalog JSON must parse as valid JSONArray", arr.length() >= 0)
    }
}
