package com.gev.lite

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The HTML-escaped URLs are not only in fresh crawls: the catalog written
 * before the escaping was understood is full of them, and rebuilding it takes a
 * week. Cleaning the URL on read is what makes the fix take effect on the next
 * launch instead of the next re-crawl.
 */
class InsecamCatalogUrlTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun aCatalogAlreadyOnDiskIsCleanedWhenItIsRead() {
        val dir = tmp.newFolder()
        File(dir, "insecam_catalog_v3.json").writeText(
            """
            {"complete":true,"entries":[
              {"id":"insecam:1","name":"Osaka · Japan · Canon","lat":34.69,"lon":135.5,
               "streamUrl":"http://10.0.0.1:8001/snap.jpg?size=640&amp;quality=1","country":"Japan"}
            ]}
            """.trimIndent(),
        )

        val entries = InsecamRepository(dir).readCache()?.entries.orEmpty()

        assertEquals(1, entries.size)
        assertEquals("http://10.0.0.1:8001/snap.jpg?size=640&quality=1", entries[0].streamUrl)
    }
}
