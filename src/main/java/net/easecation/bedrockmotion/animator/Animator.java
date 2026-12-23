package net.easecation.bedrockmotion.animator;

import lombok.Getter;
import lombok.Setter;
import net.easecation.bedrockmotion.animation.Animation;
import net.easecation.bedrockmotion.animation.vanilla.AnimationHelper;
import net.easecation.bedrockmotion.model.AnimationEventListener;
import net.easecation.bedrockmotion.model.AnimationParticleEvent;
import net.easecation.bedrockmotion.model.AnimationSoundEvent;
import net.easecation.bedrockmotion.model.IBoneModel;
import net.easecation.bedrockmotion.model.IBoneTarget;
import net.easecation.bedrockmotion.mocha.LayeredScope;
import net.easecation.bedrockmotion.mocha.MoLangEngine;
import net.easecation.bedrockmotion.mocha.MoLangEvaluationContext;
import net.easecation.bedrockmotion.mocha.OverlayBinding;
import net.easecation.bedrockmotion.pack.definitions.AnimationDefinitions;
import org.joml.Vector3f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.unnamed.mocha.runtime.Scope;
import team.unnamed.mocha.runtime.value.MutableObjectBinding;
import team.unnamed.mocha.runtime.value.Value;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public class Animator {
    private static final Logger LOGGER = LoggerFactory.getLogger(Animator.class);
    private static final Set<String> WARNED_BLEND_WEIGHTS = ConcurrentHashMap.newKeySet();

    private final AnimationEventListener listener;
    private final AnimationDefinitions.AnimationData data;
    private final AnimationClock clock;
    private final MoLangEngine.CompiledExpression animationTimeUpdate;
    /** The animation's own blend_weight; null when the author left it out. */
    private final MoLangEngine.CompiledExpression authoredBlendWeight;
    private final String[] overrideBones;

    private long animationStartMS;
    private long animationCompletedMS;
    private long lastAdvanceTick = Long.MIN_VALUE;

    private boolean donePlaying, started, firstPlay;
    private boolean completionEventsPending;
    private float lastEventSampleTime = -Float.MIN_VALUE;
    private float customAnimationTime;
    private long customTimeFrameTick = Long.MIN_VALUE;
    private int customTimePartialTickBits = Float.floatToIntBits(Float.NaN);
    private long customTimeUpdatedMillis;

    private final Vector3f TEMP_VEC = new Vector3f();
    private final LayeredScope reusableScope = new LayeredScope(Scope.create());
    private final OverlayBinding reusableOverlay = new OverlayBinding(null);

    @Setter
    private Scope baseScope;

    /** Actor context for start/loop delay evaluation; propagated by the runtime each tick/sample. */
    @Setter
    private MoLangEvaluationContext evaluationContext = MoLangEvaluationContext.EMPTY;

    @Getter @Setter
    private float blendWeight = 1.0f;

    public Animator(AnimationEventListener listener, AnimationDefinitions.AnimationData data) {
        this(listener, data, AnimationClock.SYSTEM);
    }

    public Animator(AnimationEventListener listener, AnimationDefinitions.AnimationData data, AnimationClock clock) {
        this.listener = listener;
        this.data = data;
        this.clock = clock;
        this.overrideBones = data.animation().isResetBeforePlay()
                ? data.compiled().boneAnimations().keySet().toArray(String[]::new) : new String[0];

        final String timeUpdate = data.animation().getTimePassExpression();
        try {
            this.animationTimeUpdate = timeUpdate == null || timeUpdate.isBlank()
                    ? null : MoLangEngine.compile(timeUpdate);
        } catch (IOException exception) {
            throw new IllegalArgumentException("Invalid anim_time_update in "
                    + data.animation().getIdentifier() + ": " + timeUpdate, exception);
        }

        this.authoredBlendWeight = compileBlendWeight(data.animation());

        this.animationStartMS = clock.timeMillis();
        this.customTimeUpdatedMillis = this.animationStartMS;
        this.firstPlay = true;
    }

    /**
     * Animators are created while rendering, and packs with a malformed blend_weight played fine while the
     * field was ignored, so a bad expression falls back to full weight instead of failing.
     */
    private static MoLangEngine.CompiledExpression compileBlendWeight(Animation animation) {
        final String authored = animation.getBlendWeightExpression();
        if (authored == null || authored.isBlank()) {
            return null;
        }
        try {
            return MoLangEngine.compile(authored);
        } catch (IOException | RuntimeException exception) {
            if (WARNED_BLEND_WEIGHTS.add(authored)) {
                LOGGER.warn("Ignoring invalid blend_weight in {}: {}", animation.getIdentifier(), authored, exception);
            }
            return null;
        }
    }

    public void animate(IBoneModel model) throws IOException {
        animate(model, true);
    }

    /**
     * Advances animation state (loop wraparound, start/loop delay handling, timeout stop) to the
     * current clock time without touching model bones. Tick paths call this once per tick;
     * {@code animate(model, false)} only samples bones and never mutates this state.
     */
    public void advance() {
        if (this.blendWeight <= 0 || this.baseScope == null) {
            return;
        }
        final long currentTick = this.clock.tick();
        if (currentTick == this.lastAdvanceTick) {
            return;
        }
        this.lastAdvanceTick = currentTick;

        final boolean wasDonePlaying = this.donePlaying;

        if (this.donePlaying) {
            if (isLooping()) {
                this.donePlaying = false;
                this.started = false;
                this.animationStartMS = this.animationCompletedMS;
                this.completionEventsPending = false;
            } else {
                if (!holdsOnLastFrame()) {
                    this.started = false;
                    this.completionEventsPending = false;
                }
                return;
            }
        }

        if (!this.started) {
            final float seconds = (clock.timeMillis() - this.animationStartMS) / 1000F;
            final double requiredLaunchTime;
            try {
                requiredLaunchTime = MoLangEngine.eval(this.baseScope, this.evaluationContext,
                        this.firstPlay ? this.data.animation().getStartDelay()
                                : this.data.animation().getLoopDelay()).getAsNumber();
            } catch (IOException e) {
                throw new RuntimeException("Failed to evaluate animation start/loop delay", e);
            }
            if (seconds >= requiredLaunchTime) {
                this.started = true;
                this.firstPlay = false;
                this.animationStartMS = clock.timeMillis();
                this.lastEventSampleTime = -Float.MIN_VALUE;
            }
        }

        final boolean animationFinished;
        if (!this.started || data.compiled().lengthInSeconds() <= 0) {
            animationFinished = false;
        } else if (this.animationTimeUpdate != null) {
            animationFinished = !isLooping()
                    && updateCustomAnimationTime() >= data.compiled().lengthInSeconds();
        } else {
            animationFinished = (clock.timeMillis() - this.animationStartMS) / 1000F
                    >= data.compiled().lengthInSeconds();
        }
        if (animationFinished) {
            // Every mode exposes the terminal pose for this authoritative tick. On the next
            // advance, looping animations restart, plain loop=false releases the pose, and
            // hold_on_last_frame keeps it. donePlaying is immediately visible to controllers.
            this.finishAtEnd();
        }

        dispatchEvents(!wasDonePlaying && this.donePlaying);
    }

    /**
     * With {@code fireEvents=true}: advances state (see {@link #advance()}), samples bones and fires
     * timeline/particle events - the legacy combined tick+render entry point, behavior unchanged.
     * With {@code fireEvents=false}: pure bone sampling; never reads or writes lifecycle state beyond
     * what {@link #advance()} already produced, so repeated same-frame passes stay consistent.
     */
    public void animate(IBoneModel model, boolean fireEvents) throws IOException {
        if (fireEvents) {
            this.advance();
        }
        sample(model);
    }

    private void sample(IBoneModel model) throws IOException {
        if (this.blendWeight <= 0 || !this.started || this.baseScope == null) {
            return;
        }

        final float elapsedSeconds = sampleTimeSeconds();

        // baseScope already contains complete query bindings from buildFrameScope().
        // Only overlay animation-specific anim_time/life_time.
        reusableScope.reset(this.baseScope);
        final Scope scope = reusableScope;

        float runningTime = AnimationHelper.runningSeconds(data.compiled(), elapsedSeconds);

        // Override life_time and anim_time with animation-specific values (not entity lifetime)
        // Reuse OverlayBinding instance to avoid per-frame allocation
        reusableOverlay.reset((MutableObjectBinding) this.baseScope.get("query"));
        reusableOverlay.set("anim_time", Value.of(runningTime));
        reusableOverlay.set("life_time", Value.of(runningTime));
        scope.set("query", reusableOverlay);
        scope.set("q", reusableOverlay);

        // The animation's own blend_weight multiplies the weight its owner assigned. It only scales
        // this sample: the clock and events keep running while the animation is faded out.
        final float weight = this.authoredBlendWeight == null ? this.blendWeight
                : this.blendWeight * (float) MoLangEngine.eval(scope, this.evaluationContext,
                        this.authoredBlendWeight).getAsNumber();
        if (!(weight > 0) || weight == Float.POSITIVE_INFINITY) {
            return;
        }

        // Use IBoneModel's own lazily-built bone index (cached permanently by McBoneModel)
        Map<String, IBoneTarget> boneIndex = model.getBoneIndex();
        // override_previous_animation is a per-layer sampling rule, not a first-start event.
        // Reset only named bones, before any channel (including `this`) reads the lower pose.
        for (String name : overrideBones) {
            IBoneTarget bone = boneIndex.get(name);
            if (bone != null) bone.resetForAnimationOverride();
        }

        AnimationHelper.animateAtSeconds(scope, this.evaluationContext, model, data.compiled(), elapsedSeconds,
                weight, TEMP_VEC, boneIndex);
    }

    private void dispatchEvents(boolean completedNow) {
        if (!this.started || (this.donePlaying && !completedNow && !this.completionEventsPending)) {
            return;
        }
        final float runningTimeWithoutLoop = sampleTimeSeconds();
        final float previousEventTime = runningTimeWithoutLoop < this.lastEventSampleTime
                ? -Float.MIN_VALUE : this.lastEventSampleTime;
        this.tickTimeline(previousEventTime, runningTimeWithoutLoop);
        this.tickParticleEffects(previousEventTime, runningTimeWithoutLoop);
        this.tickSoundEffects(previousEventTime, runningTimeWithoutLoop);
        this.lastEventSampleTime = runningTimeWithoutLoop;
        if (this.donePlaying) {
            this.completionEventsPending = false;
        }
    }

    private void tickTimeline(float previousTime, float runningTime) {
        final Map<Float, List<String>> timeline = this.data.animation().getTimeline();
        if (timeline.isEmpty()) {
            return;
        }

        for (Map.Entry<Float, List<String>> entry : timeline.entrySet()) {
            final float timestamp = entry.getKey();
            if (timestamp > runningTime) {
                break;
            }
            if (timestamp > previousTime && !entry.getValue().isEmpty()) {
                this.listener.onTimelineEvent(entry.getValue());
            }
        }
    }

    private void tickParticleEffects(float previousTime, float runningTime) {
        final Map<Float, List<Animation.ParticleKeyframe>> effects = this.data.animation().getParticleEffects();
        if (effects.isEmpty()) {
            return;
        }

        for (Map.Entry<Float, List<Animation.ParticleKeyframe>> entry : effects.entrySet()) {
            final float timestamp = entry.getKey();
            if (timestamp > runningTime) {
                break;
            }
            if (timestamp > previousTime) {
                for (Animation.ParticleKeyframe keyframe : entry.getValue()) {
                    this.listener.onParticleEvent(new AnimationParticleEvent(
                            keyframe.effect(), keyframe.locator(), keyframe.preEffectExpression(), this.clock.tick()));
                }
            }
        }
    }

    private void tickSoundEffects(float previousTime, float runningTime) {
        final Map<Float, List<Animation.SoundKeyframe>> effects = this.data.animation().getSoundEffects();
        for (Map.Entry<Float, List<Animation.SoundKeyframe>> entry : effects.entrySet()) {
            final float timestamp = entry.getKey();
            if (timestamp > runningTime) {
                break;
            }
            if (timestamp > previousTime) {
                for (Animation.SoundKeyframe keyframe : entry.getValue()) {
                    this.listener.onSoundEvent(new AnimationSoundEvent(
                            keyframe.effect(), keyframe.locator(), keyframe.preEffectExpression(), this.clock.tick()));
                }
            }
        }
    }

    public boolean isDonePlaying() {
        return donePlaying;
    }

    private boolean isLooping() {
        return this.data.animation().getLoop().getValue().equals(true);
    }

    private boolean holdsOnLastFrame() {
        return "hold_on_last_frame".equalsIgnoreCase(
                String.valueOf(this.data.animation().getLoop().getValue()));
    }

    public void stop() {
        this.animationStartMS = clock.timeMillis();
        this.animationCompletedMS = this.animationStartMS;
        this.donePlaying = true;
        this.started = false;
        this.completionEventsPending = false;
        this.lastEventSampleTime = -Float.MIN_VALUE;
    }

    private float sampleTimeSeconds() {
        if (this.donePlaying && data.compiled().lengthInSeconds() > 0) {
            return data.compiled().lengthInSeconds();
        }
        if (this.animationTimeUpdate == null) {
            return (clock.timeMillis() - this.animationStartMS) / 1000.0F;
        }
        return updateCustomAnimationTime();
    }

    private float updateCustomAnimationTime() {
        final long frameTick = clock.tick();
        final int partialTickBits = Float.floatToIntBits(clock.partialTick());
        if (frameTick == customTimeFrameTick
                && partialTickBits == customTimePartialTickBits) {
            return customAnimationTime;
        }

        final long nowMillis = clock.timeMillis();
        final float deltaTime = Math.max(0L, nowMillis - customTimeUpdatedMillis) / 1000.0F;
        reusableScope.reset(this.baseScope);
        reusableOverlay.reset((MutableObjectBinding) this.baseScope.get("query"));
        reusableOverlay.set("anim_time", Value.of(customAnimationTime));
        reusableOverlay.set("delta_time", Value.of(deltaTime));
        reusableScope.set("query", reusableOverlay);
        reusableScope.set("q", reusableOverlay);
        customAnimationTime = (float) MoLangEngine.eval(reusableScope, this.evaluationContext,
                animationTimeUpdate).getAsNumber();
        customTimeFrameTick = frameTick;
        customTimePartialTickBits = partialTickBits;
        customTimeUpdatedMillis = nowMillis;
        return customAnimationTime;
    }

    /** Marks a non-looping animation complete while retaining its terminal pose for sampling. */
    private void finishAtEnd() {
        this.animationCompletedMS = clock.timeMillis();
        this.donePlaying = true;
        this.started = true;
        this.completionEventsPending = true;
    }
}
