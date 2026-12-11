package io.github.internetbugs.localainotif;

import java.util.ArrayList;
import java.util.List;

/** JVM-only: use the notification scheduler's actual cutover, delivery and receipt functions. */
public final class PromptDeliveryLiveContractTest {
    private static void require(boolean value, String reason) {
        if (!value) throw new AssertionError(reason);
    }

    private static String members(String a, String b) {
        return GroupSummaryData.fingerprintParts(new ArrayList<>(List.of(a, b)));
    }

    public static void main(String[] args) {
        var zero = new NotificationSummaries.PromptVersion(0L, 0L);
        var first = zero.observe(0L);
        require(first == zero, "initial get_config zero is a valid generation");
        require(zero.observe(-1L) == zero, "reject negative revision");
        var previous = first.delivery(null, false, 1000L);
        var saved = first.observe(1L);
        require(saved != first && saved.observe(1L) == saved, "only a changed revision advances the epoch");
        var historical = saved.delivery(previous, true, 1000L);
        var repost = saved.delivery(previous, false, 1000L);
        var laterTime = saved.delivery(previous, true, 1001L);
        require(historical == previous && historical.prompts == first, "save by itself leaves the old card intact");
        require(repost != previous && repost.prompts == saved, "new record, same key/body/time, uses new prompt");
        require(laterTime != previous && laterTime.prompts == saved, "new post time also means a new delivery");

        String raw = "fixed-original-fingerprint";
        String oldA = previous.prompts.itemToken("key-A", raw);
        String oldB = previous.prompts.itemToken("key-B", raw);
        String newA = repost.prompts.itemToken("key-A", raw);
        String oldMembers = members(oldA, oldB);
        String oldGroup = first.groupToken(oldMembers);
        require(oldA.equals(historical.prompts.itemToken("key-A", raw)), "existing completed classification is retained");
        require(!oldA.equals(newA), "old classification attempts and decisions do not match equal-text reposts");
        require(!oldGroup.equals(first.groupToken(members(newA, oldB))), "reposting only one child invalidates group work");
        require(!oldGroup.equals(saved.groupToken(oldMembers)), "reposting only the summary also invalidates group work");

        require(first.accepts(first, true, 0L), "legacy/missing reply revision maps to zero");
        require(!first.accepts(first, true, 1L), "provider already advanced, scheduler not yet notified");
        require(!saved.accepts(first, true, 0L), "old success arriving late");
        require(!saved.accepts(first, true, 1L), "dispatch predates save even if provider used the new revision");
        require(!saved.accepts(first, false, 0L), "old transport failure must not re-arm retries");
        require(!saved.accepts(saved, true, 0L), "new request, stale or unversioned successful reply");
        require(saved.accepts(saved, true, 1L) && saved.accepts(saved, false, 0L),
                "matched success and same-generation transport failure retain normal handling");
        var reset = saved.observe(0L);
        require(!reset.accepts(first, true, 0L) && reset.accepts(reset, true, 0L),
                "provider reset to zero must not resurrect pre-reset work");
        require(!reset.itemToken("key-A", raw).equals(oldA), "equal persisted revision after reset is a different epoch");
        System.out.println("PromptDeliveryLiveContractTest OK");
    }
}
