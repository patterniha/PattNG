package com.v2ray.ang.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AutomaticFailoverPolicyTest {

    @Test
    fun switchesOnlyAfterTheConfiguredNumberOfConsecutiveFailures() {
        assertFalse(AutomaticFailoverPolicy.shouldFailOver(1, 2))
        assertTrue(AutomaticFailoverPolicy.shouldFailOver(2, 2))
        assertTrue(AutomaticFailoverPolicy.shouldFailOver(8, 2))
    }

    @Test
    fun triesFollowingProfilesFirstAndWrapsWithinTheSameGroup() {
        assertEquals(
            listOf("backup-b", "backup-c", "preferred"),
            AutomaticFailoverPolicy.candidateOrder(
                listOf("preferred", "backup-b", "backup-c"),
                "preferred",
            ),
        )
        assertEquals(
            listOf("preferred", "backup-b"),
            AutomaticFailoverPolicy.candidateOrder(
                listOf("preferred", "backup-b", "backup-c"),
                "backup-c",
            ),
        )
    }

    @Test
    fun deduplicatesProfilesAndNeverIncludesTheActiveProfile() {
        assertEquals(
            listOf("backup"),
            AutomaticFailoverPolicy.candidateOrder(
                listOf("active", "backup", "backup", ""),
                "active",
            ),
        )
    }

    @Test
    fun refusesToPickProfilesWhenTheActiveProfileIsNotInThatGroup() {
        assertEquals(emptyList<String>(), AutomaticFailoverPolicy.candidateOrder(listOf("other"), "active"))
    }

    @Test
    fun restoresThePreferredProfileOnlyAfterEnoughSuccessfulProbes() {
        assertFalse(AutomaticFailoverPolicy.shouldRestorePreferred("backup", "preferred", 1))
        assertTrue(AutomaticFailoverPolicy.shouldRestorePreferred("backup", "preferred", 2))
        assertFalse(AutomaticFailoverPolicy.shouldRestorePreferred("preferred", "preferred", 3))
    }
}
