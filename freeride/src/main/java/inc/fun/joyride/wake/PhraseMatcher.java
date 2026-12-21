package inc.fun.joyride.wake;

import java.util.ArrayList;
import java.util.Arrays;

/** Streaming 16 kHz feature extraction. Keeps only short-lived spectral features, never PCM. */
final class PhraseMatcher {
    private static final int FRAME = 320;  // 20 ms
    private static final int BANDS = 24;
    private static final int DIM = 12;
    private static final int MIN = 17, MAX = 125, GAP = 18;
    private static final double[] WINDOW = new double[FRAME];
    private static final double[] COEFF = new double[BANDS * 3];
    private static final double[][] COS = new double[DIM][BANDS];
    static {
        for (int i = 0; i < FRAME; i++) WINDOW[i] = .54 - .46 * Math.cos(2 * Math.PI * i / (FRAME-1));
        for (int i = 0; i < COEFF.length; i++) {
            double hz = 700 * (Math.exp(Math.log(1 + 7000.0/700) * (i+4) / (COEFF.length+4)) - 1);
            COEFF[i] = 2 * Math.cos(2 * Math.PI * hz / 16000);
        }
        for (int i = 0; i < DIM; i++) for (int b = 0; b < BANDS; b++)
            COS[i][b] = Math.cos(Math.PI * (i+1) * (b+.5) / BANDS);
    }

    private final ArrayList<float[]> frames = new ArrayList<>();
    private final double[] windowed = new double[FRAME];
    private double floor = .001, peak;
    private int quiet, active;

    private float[] features(float[] input, int offset) {
        double previous = input[offset];
        for (int i = 0; i < FRAME; i++) {
            double x = input[offset+i];
            windowed[i] = (x - .96 * previous) * WINDOW[i];
            previous = x;
        }
        float[] out = new float[DIM];
        for (int b = 0; b < BANDS; b++) {
            double power = 1e-10;
            for (int k = b*3; k < b*3+3; k++) {
                double c = COEFF[k], p = 0, q = 0;
                for (double x : windowed) {
                    double v = x + c*p - q;
                    q = p;
                    p = v;
                }
                power += p*p + q*q - c*p*q;
            }
            double value = Math.log(power);
            for (int i = 0; i < DIM; i++) out[i] += (float)(value * COS[i][b]);
        }
        return out;
    }

    /** Endpoint on a pause, with a rolling noise floor and 60 ms pre-roll. */
    float[][] accept(float[] input) {
        float[][] completed = null;
        for (int start=0; start+FRAME<=input.length; start+=FRAME) {
            double energy = 0;
            for (int i=start; i<start+FRAME; i++) energy += input[i]*input[i];
            double rms = Math.sqrt(energy/FRAME);
            floor += (rms < floor ? .15 : .006) * (rms-floor);
            boolean voiced = rms > Math.max(.00045, Math.max(floor*1.85, peak*.085));
            if (voiced) {
                active++;
                quiet = 0;
                peak = Math.max(peak, rms);
            } else quiet++;
            frames.add(features(input,start));
            if (active == 0 && frames.size()>3) frames.remove(0);
            if (active > 0 && (quiet >= GAP || frames.size()>MAX+GAP)) {
                int count = frames.size()-quiet;
                if (active>=10 && count>=MIN && count<=MAX) {
                    completed = frames.subList(0,count).toArray(new float[0][]);
                    normalize(completed);
                }
                frames.clear();
                peak = quiet = active = 0;
            }
        }
        return completed;
    }

    private static void normalize(float[][] frames) {
        float[] mean = new float[DIM];
        for (float[] frame : frames) for (int i=0; i<DIM; i++) mean[i] += frame[i]/frames.length;
        for (float[] frame : frames) {
            double sum = 1e-8;
            for (int i=0; i<DIM; i++) {
                frame[i] -= mean[i];
                sum += frame[i]*frame[i];
            }
            float scale = (float)(1/Math.sqrt(sum));
            for (int i=0; i<DIM; i++) frame[i] *= scale;
        }
    }

    // Banded dynamic time warping compensates for changes in speaking speed.
    static float distance(float[][] a, float[][] b) {
        int n = a.length, m = b.length;
        if (Math.min(n,m)*2 < Math.max(n,m)) return 1;
        float[] prev = new float[m+1], row = new float[m+1];
        Arrays.fill(prev, Float.POSITIVE_INFINITY);
        prev[0] = 0;
        for (int i=1; i<=n; i++) {
            Arrays.fill(row, Float.POSITIVE_INFINITY);
            for (int j=1; j<=m; j++) {
                if (Math.abs(i/(float)n-j/(float)m)>.22f) continue;
                float cost = 1;
                for (int d=0; d<DIM; d++) cost -= a[i-1][d]*b[j-1][d];
                row[j] = Math.min(prev[j-1]+2*cost, Math.min(prev[j],row[j-1])+cost+.10f);
            }
            float[] tmp = row; row = prev; prev = tmp;
        }
        return prev[m]/(n+m);
    }

    static byte[] pack(float[][] a) {
        byte[] out = new byte[a.length * DIM];
        int pos=0;
        for (float[] frame : a) for (float x : frame) out[pos++] = (byte)Math.round(127*x);
        return out;
    }

    static float[][] unpack(byte[] data) {
        int n=data.length/DIM;
        if (n<MIN || n>MAX || data.length!=n*DIM) throw new IllegalArgumentException();
        float[][] out=new float[n][DIM];
        for (int i=0; i<data.length; i++) out[i/DIM][i%DIM] = data[i]/127f;
        return out;
    }
}
