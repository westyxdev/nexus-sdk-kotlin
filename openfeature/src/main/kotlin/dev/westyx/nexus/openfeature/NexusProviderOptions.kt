package dev.westyx.nexus.openfeature

import org.slf4j.Logger
import org.slf4j.LoggerFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Options for [NexusProvider]. Every value has a working default; construct one only to
 * change something.
 *
 * Values are validated in the constructor, next to the client the provider wraps - not at
 * every evaluation, where a bad value would resurface days later as unexplained load with
 * nothing pointing at the cause.
 *
 * @param targetingTtl how long a targeted evaluation is reused for the same user and flag
 *   before the provider asks again. A longer window costs fewer requests and delays how
 *   quickly a cohort or rollout change becomes visible; a shorter one does the opposite.
 *   Zero or negative is rejected rather than read as "no caching": it would turn every
 *   evaluation into a network call, which is the regression the memo exists to prevent,
 *   reached by configuration instead of by code.
 * @param maxTargetingKeys how many users' targeted results are held at once. A provider is
 *   an application-lifetime singleton, so without a bound it would accumulate an entry per
 *   user for the life of the process. Reaching the bound evicts expired entries first, then
 *   the earliest-expiring entry.
 * @param addonSuppression how long the provider stops calling `evaluate-ab` after the
 *   backend reports the AB Testing add-on is not active. A throttle, not a latch: a project
 *   that buys the add-on starts getting targeted results within this window with nothing to
 *   restart, and any success clears it immediately.
 * @param logger where the provider writes its diagnostics. Defaults to the SLF4J logger named
 *   `dev.westyx.nexus.openfeature`, which is the same facade [dev.westyx.nexus.NexusConfig]
 *   uses - so a consumer who configured a logger there can pass the same one here and see the
 *   provider's records alongside the client's. The provider cannot borrow the client's logger:
 *   it is private, and the OpenFeature API passes none into a resolve method.
 */
public class NexusProviderOptions(
    public val targetingTtl: Duration = 30.seconds,
    public val maxTargetingKeys: Int = 10_000,
    public val addonSuppression: Duration = 5.minutes,
    public val logger: Logger = LoggerFactory.getLogger("dev.westyx.nexus.openfeature"),
) {
    init {
        require(targetingTtl.isPositive()) {
            "nexus-openfeature: targetingTtl must be positive (got $targetingTtl); " +
                "a zero or negative window would make every evaluation a network call."
        }
        require(maxTargetingKeys > 0) {
            "nexus-openfeature: maxTargetingKeys must be positive (got $maxTargetingKeys)."
        }
        require(!addonSuppression.isNegative()) {
            "nexus-openfeature: addonSuppression cannot be negative (got $addonSuppression)."
        }
    }
}
