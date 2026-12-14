package com.aibrain.chat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The router's four KPIs and the choice of a route from measured outcomes (plan §13). Pure; a value
 * that was not measured is null, never zero. Nothing records these yet (telemetry comes next).
 */
final class RouterKpi {

    /**
     * One attempt, review or reopening of a task; the last record of a task says whether it is
     * accepted. {@code usage} is in the provider's own unit, {@code humanMinutes} active work only.
     */
    record Entry(String taskId, String provider, boolean accepted, Double usage, Double humanMinutes,
                 double approvalWaitMinutes, boolean followUpComplete, boolean escapedDefect) {}

    record Kpi(int accepted, int unresolved, int followUpPending, Double usagePerAccepted,
               Double humanMinutesPerAccepted, Double acceptedPerDay, Double escapeRate, double approvalWaitMinutes) {}

    /** One provider's cohort over {@code days} calendar days; the other provider's entries are not mixed in. */
    static Kpi compute(String provider, List<Entry> entries, double days) {
        Map<String, List<Entry>> tasks = new LinkedHashMap<>();
        for (Entry e : entries)
            if (e.provider().equals(provider)) tasks.computeIfAbsent(e.taskId(), k -> new ArrayList<>()).add(e);
        int accepted = 0, unresolved = 0, pending = 0, mature = 0, escaped = 0;
        double usage = 0, human = 0, waiting = 0;
        boolean usageKnown = true, humanKnown = true;
        for (List<Entry> task : tasks.values()) {
            for (Entry e : task) {
                if (e.usage() == null) usageKnown = false;
                else usage += e.usage();
                if (e.humanMinutes() == null) humanKnown = false;
                else human += e.humanMinutes();
                waiting += e.approvalWaitMinutes();
            }
            Entry last = task.get(task.size() - 1);
            if (!last.accepted()) {
                unresolved++;
                continue;
            }
            accepted++;
            if (!last.followUpComplete()) pending++;
            else {
                mature++;
                if (task.stream().anyMatch(Entry::escapedDefect)) escaped++;
            }
        }
        return new Kpi(accepted, unresolved, pending,
            accepted > 0 && usageKnown ? usage / accepted : null,
            accepted > 0 && humanKnown ? human / accepted : null,
            days > 0 ? accepted / days : null,
            mature > 0 ? (double) escaped / mature : null,
            waiting);
    }

    // ---- selection ----

    static final int MIN_SAMPLES = 5;
    static final double HUMAN_WEIGHT = 0.45, USAGE_WEIGHT = 0.30, TIME_WEIGHT = 0.25;

    /** What matched past tasks of one route cost end to end (retries and reviews included). */
    record Evidence(Router.Step route, int samples, double usage, double humanMinutes, double duration,
                    double firstPass, double severeEscapeRate) {}

    /**
     * The best route of the decision's chain by evidence, against the provider's baseline for this
     * kind of task; empty = not enough evidence, keep the rules. Only chain steps compete, so a
     * critical task never gets a cheaper model this way; steps needing approval are not picked.
     */
    static Optional<Router.Step> select(Router.Decision d, List<Evidence> evidence, Evidence baseline) {
        if (baseline == null || baseline.samples() < MIN_SAMPLES || baseline.usage() <= 0
                || baseline.humanMinutes() <= 0 || baseline.duration() <= 0) return Optional.empty();
        Router.Step best = null;
        double score = Double.MAX_VALUE;
        for (Evidence e : evidence) {
            if (!d.chain().contains(e.route()) || e.route().needsApproval() || e.samples() < MIN_SAMPLES) continue;
            if (e.firstPass() < baseline.firstPass() || e.severeEscapeRate() > baseline.severeEscapeRate()) continue;
            double s = HUMAN_WEIGHT * e.humanMinutes() / baseline.humanMinutes()
                + USAGE_WEIGHT * e.usage() / baseline.usage()
                + TIME_WEIGHT * e.duration() / baseline.duration();
            if (s < score) {
                score = s;
                best = e.route();
            }
        }
        return Optional.ofNullable(best);
    }

    private RouterKpi() {}
}
