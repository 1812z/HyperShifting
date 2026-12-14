package dev.island.iosanim.anim;

/**
 * Closed-form damped spring, in the same parameterization iOS and FOLME use:
 * {@code response} is the undamped period {@code 2*pi/omega0} in seconds and {@code damping} is
 * the damping ratio. {@link #progress} returns the fraction of the remaining distance covered
 * at time {@code t} for a unit step, optionally carrying an initial velocity.
 */
public final class SpringModel {

    private final double zeta;
    private final double omega0;

    public SpringModel(double dampingRatio, double responseSeconds) {
        this.zeta = Math.max(0.0, dampingRatio);
        this.omega0 = 2.0 * Math.PI / Math.max(1e-4, responseSeconds);
    }

    public double dampingRatio() {
        return zeta;
    }

    public double responseSeconds() {
        return 2.0 * Math.PI / omega0;
    }

    /**
     * Fraction of the step covered at {@code t} seconds.
     *
     * @param initialVelocity initial velocity in "fraction of the step per second"
     */
    public float progress(double t, double initialVelocity) {
        if (t <= 0.0) {
            return 0f;
        }
        double x0 = -1.0; // start one unit away from the target
        double v0 = initialVelocity;
        double decay = Math.exp(-zeta * omega0 * t);
        double value;
        if (zeta < 1.0) {
            double omegaD = omega0 * Math.sqrt(1.0 - zeta * zeta);
            double b = (zeta * omega0 * x0 + v0) / omegaD;
            value = decay * (x0 * Math.cos(omegaD * t) + b * Math.sin(omegaD * t));
        } else if (zeta == 1.0) {
            double b = zeta * omega0 * x0 + v0;
            value = decay * (x0 + b * t);
        } else {
            double s = Math.sqrt(zeta * zeta - 1.0);
            double r1 = -omega0 * (zeta - s);
            double r2 = -omega0 * (zeta + s);
            double c2 = (v0 - r1 * x0) / (r2 - r1);
            double c1 = x0 - c2;
            value = c1 * Math.exp(r1 * t) + c2 * Math.exp(r2 * t);
        }
        return (float) (1.0 + value);
    }

    /** Time after which the remaining distance stays below {@code threshold} of the step. */
    public double settleSeconds(double threshold, double initialVelocity) {
        double step = 1.0 / 240.0;
        for (double t = step; t < 5.0; t += step) {
            if (Math.abs(1.0 - progress(t, initialVelocity)) > threshold) {
                continue;
            }
            boolean settled = true;
            for (double u = t; u < t + 0.1; u += step) {
                if (Math.abs(1.0 - progress(u, initialVelocity)) > threshold) {
                    settled = false;
                    break;
                }
            }
            if (settled) {
                return t;
            }
        }
        return 5.0;
    }
}
