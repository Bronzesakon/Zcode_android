package com.zcode.remote.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BlobSavePolicyTest {

    @Test
    fun `only trusted https blob origins are accepted`() {
        assertTrue(BlobSavePolicy.isAllowedUrl("blob:https://zcode.z.ai/1234-5678"))
        assertTrue(BlobSavePolicy.isAllowedUrl("blob:https://chat.z.ai/1234-5678"))
        assertTrue(BlobSavePolicy.isAllowedUrl("BLOB:https://zcode.z.ai/1234-5678"))
        for (rejected in listOf(
            "blob:http://zcode.z.ai/1234-5678",
            "blob:https://evil.example/1234-5678",
            "blob:https://zcode.z.ai.evil.example/1234-5678",
            "blob:null/1234-5678",
            "data:text/plain;base64,SGk=",
            "https://zcode.z.ai/a.apk",
            "",
            "   ",
        )) {
            assertFalse("必须拒绝：$rejected", BlobSavePolicy.isAllowedUrl(rejected))
        }
        assertFalse(BlobSavePolicy.isAllowedUrl(null))
    }

    @Test
    fun `size limit matches the official page`() {
        assertEquals(50L * 1024L * 1024L, BlobSavePolicy.MAX_BYTES)
    }
}
