package cloud.alvaschul.dashphone;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

final class LogStore {
    private static final int MAX = 50;
    private static final ArrayDeque<String> LINES = new ArrayDeque<String>();

    private LogStore() {}

    static synchronized void add(String msg) {
        String ts = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        LINES.addLast(ts + "  " + msg);
        while (LINES.size() > MAX) LINES.removeFirst();
    }

    static synchronized String dump() {
        StringBuilder sb = new StringBuilder();
        for (String l : LINES) sb.append(l).append('\n');
        return sb.toString();
    }
}
