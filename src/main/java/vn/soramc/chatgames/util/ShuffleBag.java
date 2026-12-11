package vn.soramc.chatgames.util;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Túi xáo trộn an toàn luồng, đảm bảo đi hết 1 vòng câu hỏi trước khi lặp lại.
 */
public final class ShuffleBag<T> {

    private final List<T> source;
    private final List<T> remaining;

    public ShuffleBag(final List<T> items) {
        if (items == null || items.isEmpty()) {
            throw new IllegalArgumentException("ShuffleBag items cannot be empty");
        }
        this.source = List.copyOf(items);
        this.remaining = new ArrayList<>(this.source);
        Collections.shuffle(this.remaining, ThreadLocalRandom.current());
    }

    public synchronized T next() {
        if (this.remaining.isEmpty()) {
            this.remaining.addAll(this.source);
            Collections.shuffle(this.remaining, ThreadLocalRandom.current());
        }
        return this.remaining.remove(this.remaining.size() - 1);
    }

    public int size() {
        return this.source.size();
    }
}
