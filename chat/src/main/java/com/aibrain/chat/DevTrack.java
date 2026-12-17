package com.aibrain.chat;

import org.sqlite.SQLiteConfig;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A task's title, description and requirement, read from DevTrack's database. Read-only, always. */
final class DevTrack {

    static final Pattern KEY = Pattern.compile("(TASK|BUG)-0*(\\d+)", Pattern.CASE_INSENSITIVE);

    record Task(String title, String text, String requirement) {}

    static Path database() {
        String set = System.getenv("AIBRAIN_DEVTRACK_DB");
        if (set != null && !set.isBlank()) return Path.of(set);
        return Path.of(System.getenv().getOrDefault("HOME", System.getProperty("user.home")), ".devtrack", "tracker.sqlite3");
    }

    /** Null when DevTrack is not there, cannot be read or has no such item. */
    static Task find(String key) {
        Matcher m = KEY.matcher(key);
        Path db = database();
        if (!m.matches() || !Files.isRegularFile(db)) return null;
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        config.setBusyTimeout(2000);
        try (Connection c = config.createConnection("jdbc:sqlite:" + db)) {
            long id = Long.parseLong(m.group(2));
            String kind = m.group(1).toLowerCase(java.util.Locale.ROOT);
            String title, text;
            try (PreparedStatement p = c.prepareStatement("SELECT title, description, labels FROM items WHERE id=? AND kind=?")) {
                p.setLong(1, id);
                p.setString(2, kind);
                try (ResultSet r = p.executeQuery()) {
                    if (!r.next()) return null;
                    title = r.getString(1);
                    text = title + "\n" + r.getString(2) + "\n" + r.getString(3);
                }
            }
            StringBuilder requirement = new StringBuilder();
            String link = kind.equals("task") ? "requirement_tasks l ON l.requirement_id=q.id WHERE l.task_id=?"
                : "requirement_bugs l ON l.requirement_id=q.id WHERE l.bug_id=?";
            try (PreparedStatement p = c.prepareStatement(
                    "SELECT q.code, q.title, q.acceptance_criteria FROM requirements q JOIN " + link)) {
                p.setLong(1, id);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next())
                        requirement.append(r.getString(1)).append(' ').append(r.getString(2)).append('\n')
                            .append(r.getString(3)).append('\n');
                }
            }
            return new Task(title, text, requirement.length() == 0 ? null : requirement.toString().strip());
        } catch (Exception e) {
            System.err.println("aibrain-chat: DevTrack nu a putut fi citit: " + e.getMessage());
            return null;
        }
    }

    /** The status now of the tasks and bugs named in {@code text}, by key as DevTrack writes it; empty without DevTrack. */
    static java.util.Map<String, String> statuses(String text) {
        java.util.Map<String, String> out = new java.util.LinkedHashMap<>();
        Path db = database();
        Matcher m = KEY.matcher(text);
        if (!m.find() || !Files.isRegularFile(db)) return out;
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        config.setBusyTimeout(2000);
        try (Connection c = config.createConnection("jdbc:sqlite:" + db);
             PreparedStatement p = c.prepareStatement("SELECT status FROM items WHERE id=? AND kind=?")) {
            do {
                p.setLong(1, Long.parseLong(m.group(2)));
                p.setString(2, m.group(1).toLowerCase(java.util.Locale.ROOT));
                try (ResultSet r = p.executeQuery()) {
                    if (r.next()) out.put(m.group().toUpperCase(java.util.Locale.ROOT), r.getString(1));
                }
            } while (m.find());
        } catch (Exception e) {
            System.err.println("aibrain-chat: DevTrack nu a putut fi citit: " + e.getMessage());
        }
        return out;
    }

    private DevTrack() {}
}
