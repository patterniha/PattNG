package com.v2ray.ang.core

/**
 * Pure ordering and hysteresis rules for automatic profile failover.
 * Profiles are considered only within the selected profile's subscription group.
 */
internal object AutomaticFailoverPolicy {
    fun shouldFailOver(consecutiveFailures: Int, failureThreshold: Int): Boolean =
        consecutiveFailures >= failureThreshold.coerceIn(1, 5)

    /**
     * Returns the remaining profiles in group order, beginning after the current profile and
     * wrapping once. An unknown current profile cannot trigger a cross-group swap.
     */
    fun candidateOrder(groupGuids: List<String>, currentGuid: String): List<String> {
        val uniqueGuids = groupGuids.filter(String::isNotBlank).distinct()
        val currentIndex = uniqueGuids.indexOf(currentGuid)
        if (currentIndex < 0) return emptyList()
        return uniqueGuids.drop(currentIndex + 1) + uniqueGuids.take(currentIndex)
    }

    fun shouldRestorePreferred(
        activeGuid: String,
        preferredGuid: String,
        consecutiveHealthyProbes: Int,
        successThreshold: Int = 2,
    ): Boolean =
        activeGuid != preferredGuid && consecutiveHealthyProbes >= successThreshold.coerceAtLeast(1)
}
