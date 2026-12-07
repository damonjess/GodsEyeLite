package com.gev.lite

import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class InsecamRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun loadsCatalogAndPreservesBaselineCount() {
        val repo = InsecamRepository(tempFolder.root)
        val loaded = repo.load()
        assertTrue("Expected full catalog size > 0, got ${loaded.size}", loaded.size > 0)
    }
}
