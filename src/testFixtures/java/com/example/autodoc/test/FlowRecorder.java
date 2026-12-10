package com.example.autodoc.test;

import com.example.autodoc.boot.AutodocObservationKeys;
import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationView;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.springframework.core.env.PropertyResolver;

/**
 * Builds the step tree as observations start and stop. Ignores observations without an autodoc.step key
 * (such as Boot's HTTP observations) but walks through them to find a step's parent. Downstream calls that
 * {@link AutodocWireMock} reports become steps too, under the step that was open when they arrived.
 */
public class FlowRecorder {

    record Note(long seq, String text) {
    }

    static final class Step {
        /** The @FlowStep's observation, or null for a downstream call. */
        final Observation.Context context;
        final String action;
        final String participant;
        final long startSeq;
        volatile long stopSeq = Long.MAX_VALUE;
        final List<Step> children = new CopyOnWriteArrayList<>();
        final List<Note> notes = new CopyOnWriteArrayList<>();
        private final String callFailure;

        Step(Observation.Context context, String action, String participant, long startSeq) {
            this(context, action, participant, startSeq, null);
        }

        private Step(Observation.Context context, String action, String participant, long startSeq,
                     String callFailure) {
            this.context = context;
            this.action = action;
            this.participant = participant;
            this.startSeq = startSeq;
            this.callFailure = callFailure;
        }

        boolean isDownstreamCall() {
            return context == null;
        }

        /** A note that failed to evaluate, or null. */
        String problem() {
            KeyValue problem = isDownstreamCall() ? null
                    : context.getHighCardinalityKeyValue(AutodocObservationKeys.PROBLEM_KEY);
            return problem == null ? null : problem.getValue();
        }

        /** The exception's name, or a failed call's status or fault; null when it succeeded. */
        String failure() {
            if (isDownstreamCall()) {
                return callFailure;
            }
            Throwable error = context.getError();
            return error == null ? null : error.getClass().getSimpleName();
        }

        /** This step and all its descendants, depth first in start order. */
        Stream<Step> flatten() {
            return Stream.concat(Stream.of(this), children.stream()
                    .sorted(Comparator.comparingLong(s -> s.startSeq))
                    .flatMap(Step::flatten));
        }
    }

    private final PropertyResolver properties;
    private final AtomicLong seq = new AtomicLong();
    private final Map<Object, Step> byContext = Collections.synchronizedMap(new IdentityHashMap<>());
    private final List<Step> roots = new CopyOnWriteArrayList<>();

    /** A field, not a bean, so Boot doesn't auto-register it a second time. */
    final ObservationHandler<Observation.Context> handler = new ObservationHandler<>() {
        @Override
        public boolean supportsContext(Observation.Context ctx) {
            return true;
        }

        @Override
        public void onStart(Observation.Context ctx) {
            KeyValue action = ctx.getLowCardinalityKeyValue(AutodocObservationKeys.STEP_KEY);
            KeyValue participant = ctx.getLowCardinalityKeyValue(AutodocObservationKeys.PARTICIPANT_KEY);
            if (action == null || participant == null) {
                return;
            }
            Step step = new Step(ctx, action.getValue(), participant.getValue(), seq.incrementAndGet());
            byContext.put(ctx, step);
            Step parent = nearestFlowParent(ctx);
            (parent == null ? roots : parent.children).add(step);
        }

        @Override
        public void onEvent(Observation.Event event, Observation.Context ctx) {
            Step step = byContext.get(ctx);
            if (step != null && AutodocObservationKeys.NOTE_EVENT.equals(event.getName())) {
                step.notes.add(new Note(seq.incrementAndGet(), event.getContextualName()));
            }
        }

        @Override
        public void onStop(Observation.Context ctx) {
            Step step = byContext.get(ctx);
            if (step != null) {
                step.stopSeq = seq.incrementAndGet();
            }
        }
    };

    /** @param properties the configuration of the context being recorded, so scenarios can check it */
    public FlowRecorder(PropertyResolver properties) {
        this.properties = properties;
    }

    PropertyResolver properties() {
        return properties;
    }

    List<Step> roots() {
        return roots.stream().sorted(Comparator.comparingLong(s -> s.startSeq)).toList();
    }

    /**
     * Records a downstream call as a step under the innermost @FlowStep still open, which is the one waiting
     * for this call. Skipped inside a step on another participant than its caller's, since that step
     * already stands for a call to another system.
     *
     * @param failure the failed status or fault, or null when the call succeeded
     */
    void downstreamCall(String action, String participant, String failure) {
        Step caller = null;
        String callerOf = null;
        List<Step> level = roots;
        while (true) {
            List<Step> open = level.stream()
                    .filter(s -> !s.isDownstreamCall() && s.stopSeq == Long.MAX_VALUE).toList();
            if (open.size() != 1) {
                break;
            }
            callerOf = caller == null ? null : caller.participant;
            caller = open.get(0);
            level = caller.children;
        }
        if (caller == null) {
            // Nothing open, such as a call made after its step returned: the entry step made it.
            if (roots.isEmpty()) {
                return;
            }
            caller = roots().get(0);
        } else if (callerOf != null && !callerOf.equals(caller.participant)) {
            return;
        }
        Step call = new Step(null, action, participant, seq.incrementAndGet(), failure);
        call.stopSeq = seq.incrementAndGet();
        caller.children.add(call);
    }

    public void clear() {
        roots.clear();
        byContext.clear();
        seq.set(0);
    }

    private Step nearestFlowParent(Observation.ContextView ctx) {
        ObservationView parent = ctx.getParentObservation();
        while (parent != null) {
            Step s = byContext.get(parent.getContextView());
            if (s != null) {
                return s;
            }
            parent = parent.getContextView().getParentObservation();
        }
        return null;
    }
}
