package io.github.internetbugs.localainotif;

import android.app.Notification;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Host regressions for selecting ordinary inputs while retaining display membership. */
public final class MixedGroupSummaryContractTest {
    private static final int ONGOING = Notification.FLAG_ONGOING_EVENT;
    private static final int FOREGROUND = Notification.FLAG_FOREGROUND_SERVICE;
    private static int assertions;

    private record Child(String key, long postTime, int flags, String text) {}

    private static List<Child> inputs(List<Child> group) {
        return GroupSummaryData.ordinarySummaryChildren(group, Child::flags);
    }

    private static String contentFingerprint(List<Child> children) {
        ArrayList<String> items = new ArrayList<>();
        for (Child child : children) {
            items.add(GroupSummaryData.itemFingerprint(child.key, "", child.text));
        }
        return GroupSummaryData.fingerprintParts(items);
    }

    private static String renderFingerprint(List<Child> children, boolean ordinaryGroup) {
        ArrayList<String> items = new ArrayList<>();
        for (Child child : children) {
            items.add(GroupSummaryData.groupVersionPart(child.key, child.postTime,
                    child.flags, ordinaryGroup));
        }
        return GroupSummaryData.fingerprintParts(items);
    }

    private static void check(String label, boolean condition) {
        if (!condition) throw new AssertionError(label);
        assertions++;
        System.out.println("PASS " + label);
    }

    public static void main(String[] args) {
        Child a = new Child("normal-1", 1, 0, "模拟任务改期，改为三点半，会议地点不变。");
        Child b = new Child("normal-2", 2, Notification.FLAG_AUTO_CANCEL, "测试清单已更新，请用最新版。");
        Child navigation = new Child("navigation", 3, ONGOING | FOREGROUND, "synthetic navigation state");
        Child navUpdate = new Child("navigation", 4, ONGOING | FOREGROUND, "updated synthetic state");
        Child foregroundOnly = new Child("service", 5, FOREGROUND, "synthetic service");
        Child ongoingOnly = new Child("ongoing", 6, ONGOING, "synthetic status");
        List<Child> mixed = List.of(a, navigation, b);
        List<Child> refreshed = List.of(a, navUpdate, b);
        check("navigation is not a group summary input", inputs(mixed).equals(List.of(a, b)));
        check("foreground-only and ongoing-only children are excluded",
                inputs(List.of(a, foregroundOnly, b, ongoingOnly)).equals(List.of(a, b)));
        check("an ordinary group keeps its existing inputs", inputs(List.of(a, b)).equals(List.of(a, b)));
        check("one ordinary child cannot reach the two-input minimum", inputs(List.of(a, navigation)).size() == 1);
        check("no input remains when all children are ongoing or services",
                inputs(List.of(navigation, ongoingOnly, foregroundOnly)).isEmpty());
        check("an ongoing-marked group header is not an excluded child",
                !GroupSummaryData.skipsOrdinarySummary(Notification.FLAG_GROUP_SUMMARY | ONGOING));
        Child blank = new Child("blank", 7, 0, "");
        check("other ordinary-group validation is not bypassed by dropping blank children",
                inputs(List.of(a, b, blank, navigation)).contains(blank));
        check("navigation refresh leaves the ordinary input fingerprint unchanged",
                contentFingerprint(inputs(mixed)).equals(contentFingerprint(inputs(refreshed))));
        check("navigation refresh leaves the ordinary display fingerprint unchanged",
                renderFingerprint(mixed, true).equals(renderFingerprint(refreshed, true)));
        check("rendering still checks whole-group membership",
                !renderFingerprint(mixed, true).equals(renderFingerprint(List.of(a, b), true)));
        Child normalUpdate = new Child(b.key, 8, b.flags, "测试清单已撤回。");
        List<Child> changed = List.of(a, navigation, normalUpdate);
        check("normal updates invalidate the input and display versions",
                !contentFingerprint(inputs(mixed)).equals(contentFingerprint(inputs(changed)))
                        && !renderFingerprint(mixed, true).equals(renderFingerprint(changed, true)));
        Child converted = new Child(navigation.key, navigation.postTime, 0, "synthetic normal message");
        check("a service becoming ordinary changes both the input list and display version",
                inputs(List.of(a, converted, b)).size() == 3
                        && !renderFingerprint(mixed, true).equals(renderFingerprint(List.of(a, converted, b), true)));
        check("priority group display keeps timestamp-based checks",
                !renderFingerprint(mixed, false).equals(renderFingerprint(refreshed, false)));
        checkShadePlacement(a, b, navigation);
        System.out.println("OK assertions=" + assertions);
    }

    private static void checkShadePlacement(Child a, Child b, Child navigation) {
        String group = "synthetic-group";
        Child island = new Child("focus", 9, 0, "Synthetic live status shown separately");
        var standalone = new NotificationPresentation.Placement(island.postTime, NotificationPresentation.STANDALONE);
        var grouped = new NotificationPresentation.Placement(island.postTime, group);
        var aPlacement = new NotificationPresentation.Placement(a.postTime, group);
        var bPlacement = new NotificationPresentation.Placement(b.postTime, group);
        Map<String, NotificationPresentation.Placement> reported = Map.of(
                a.key, aPlacement, b.key, bPlacement, island.key, standalone);
        List<Child> server = List.of(a, island, b);
        List<Child> display = NotificationPresentation.shadeGroupChildren(
                server, group, Child::postTime, child -> reported.get(child.key));
        check("a focus card rendered standalone is neither a display member nor a summary input",
                display.equals(List.of(a, b)) && inputs(display).equals(List.of(a, b)));
        check("the written display fingerprint now matches the two attached shade rows",
                renderFingerprint(display, true).equals(renderFingerprint(List.of(b, a), true))
                        && !renderFingerprint(server, true).equals(renderFingerprint(display, true)));
        check("adding a standalone card does not alter the inference content fingerprint",
                contentFingerprint(inputs(display)).equals(contentFingerprint(List.of(a, b))));
        check("a row actually reattached can rejoin the same group without a repost",
                !standalone.equals(grouped) && NotificationPresentation.shadeGroupChildren(
                        server, group, Child::postTime, child -> child == island ? grouped : reported.get(child.key))
                        .equals(server));
        check("missing or stale render metadata keeps the original membership",
                NotificationPresentation.shadeGroupChildren(server, group, Child::postTime,
                        child -> child == island ? null : reported.get(child.key)).equals(server)
                        && NotificationPresentation.shadeGroupChildren(server, group, Child::postTime,
                                child -> child == island
                                        ? new NotificationPresentation.Placement(island.postTime - 1,
                                                NotificationPresentation.STANDALONE)
                                        : reported.get(child.key)).equals(server));
        check("unknown group differs from a confirmed standalone row",
                !new NotificationPresentation.Placement(island.postTime, null)
                        .outsideGroup(group, island.postTime)
                        && standalone.outsideGroup(group, island.postTime));
        check("a child attached to a different rendered group is not borrowed",
                new NotificationPresentation.Placement(island.postTime, "other-group")
                        .outsideGroup(group, island.postTime));
        List<Child> withNavigation = NotificationPresentation.shadeGroupChildren(
                List.of(a, island, b, navigation), group, Child::postTime, child -> reported.get(child.key));
        check("attached navigation stays in display checks but not in prompts",
                withNavigation.equals(List.of(a, b, navigation)) && inputs(withNavigation).equals(List.of(a, b)));
    }
}
