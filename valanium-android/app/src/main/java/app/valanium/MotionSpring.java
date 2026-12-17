package app.valanium;

import android.animation.ValueAnimator;
import android.view.animation.LinearInterpolator;

/** Critically damped motion. Redirecting a running spring preserves its velocity. */
final class MotionSpring {
    interface Update { void draw(float position); }
    private final ValueAnimator clock = ValueAnimator.ofFloat(0, 1);
    private final Update update;
    private float position, velocity, target, start, slope;
    private static final float OMEGA = 21f;

    MotionSpring(Update update) {
        this.update = update;
        clock.setDuration(450);
        clock.setInterpolator(new LinearInterpolator());
        clock.addUpdateListener(animation -> {
            float fraction = animation.getAnimatedFraction();
            float t = fraction * .45f;
            float decay = (float) Math.exp(-OMEGA * t);
            float delta = (start - target + slope * t) * decay;
            position = fraction == 1 ? target : target + delta;
            velocity = fraction == 1 ? 0 : slope * decay - OMEGA * delta;
            update.draw(position);
        });
    }

    void snap(float value) {
        clock.cancel();
        velocity = 0;
        position = target = value;
        update.draw(value);
    }

    void animateTo(float value) {
        if (!ValueAnimator.areAnimatorsEnabled()) snap(value);
        else if (value != target) release(position, velocity, value);
    }

    void release(float from, float speed, float to) {
        if (!ValueAnimator.areAnimatorsEnabled()) { snap(to); return; }
        clock.cancel();
        position = start = from;
        target = to;
        slope = speed + OMEGA * (from - to);
        clock.start();
    }
}
