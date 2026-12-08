package moe.flinty.oamail.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class IdentityTest {
    @Test
    fun differentUsersNeverShareMailKeys() {
        val one = IdentityKey("https://archive.example/api/v1/", "one")
        val two = IdentityKey("https://archive.example/api/v1/", "two")
        assertNotEquals(MailKey(one, "mail-1"), MailKey(two, "mail-1"))
    }

    @Test
    fun differentApiSubpathsNeverShareMailKeys() {
        val one = IdentityKey("https://archive.example/one/api/v1/", "user")
        val two = IdentityKey("https://archive.example/two/api/v1/", "user")
        assertNotEquals(MailKey(one, "mail-1"), MailKey(two, "mail-1"))
    }

    @Test
    fun differentServerIdsRemainDistinct() {
        val identity = IdentityKey("https://archive.example/api/v1/", "user")
        assertNotEquals(MailKey(identity, "01"), MailKey(identity, "1"))
    }

    @Test
    fun sameIdentityAndServerIdShareMailKeys() {
        val one = MailKey(IdentityKey("https://archive.example/api/v1/", "user"), "mail-1")
        val two = MailKey(IdentityKey("https://archive.example/api/v1/", "user"), "mail-1")
        assertEquals(one, two)
        assertEquals(one.hashCode(), two.hashCode())
    }

    @Test
    fun replacementSessionHasDistinctStampWithoutChangingIdentity() {
        val identity = IdentityKey("https://archive.example/api/v1/", "user")
        val before = SessionStamp(identity, 1L)
        val after = SessionStamp(identity, 2L)
        assertNotEquals(before, after)
        assertEquals(before.identity, after.identity)
    }
}
