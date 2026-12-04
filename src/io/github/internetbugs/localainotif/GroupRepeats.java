package io.github.internetbugs.localainotif;

import java.util.List;

/** Counts identical inputs in the bounded prompt window, retaining the latest occurrence. */
final class GroupRepeats {
    private GroupRepeats() {}

    static int[] count(List<String> messages, List<String> titles, int limit) {
        int size = Math.min(limit, messages.size());
        int start = messages.size() - size;
        int[] counts = new int[size];
        boolean found = false;
        for (int i = size - 1; i >= 0; i--) {
            counts[i] = 1;
            String title = titles.get(start + i);
            String body = messages.get(start + i);
            if (title == null || title.isBlank() || body == null || body.isBlank()) continue;
            for (int j = i + 1; j < size; j++) {
                if (counts[j] > 0 && title.equals(titles.get(start + j))
                        && body.equals(messages.get(start + j))) {
                    counts[i] = 0;
                    counts[j]++;
                    found = true;
                    break;
                }
            }
        }
        return found ? counts : null;
    }
}
