/***
    Copyright 2026 by Adam Schabtach
    Licensed under the Apache License version 2.0
*/

package edisyn.synth.novationpeak;

import edisyn.*;
import edisyn.gui.*;
import java.awt.*;
import java.awt.event.*;
import java.awt.geom.*;
import javax.swing.*;

/** The wavetable editor's custom views: a wave, the Shape preview and a drawable harmonic graph. */
final class WaveViews
    {
    private WaveViews() { }

    static final int SHAPE_STEPS_PER_WAVE = 32;     // measured on the Peak (captures/waves/shape-20261115)

    /** The weight of each wave at a Manual Shape value: wave k alone at 32(k-1), linear between. */
    static double[] shapeWeights(int shape)
        {
        double[] w = new double[PeakWave.WAVES];
        int s = Math.max(0, Math.min(127, shape));
        int i = s / SHAPE_STEPS_PER_WAVE;
        double frac = (s % SHAPE_STEPS_PER_WAVE) / (double)SHAPE_STEPS_PER_WAVE;
        w[i] = 1.0 - frac;
        if (frac > 0.0) w[i + 1] = frac;
        return w;
        }

    /** Paints samples (payload units, ±8192 full scale) as a line in r. */
    static void paintWave(Graphics2D g, double[] x, Rectangle r, Color line)
        {
        g.setColor(Style.BACKGROUND_COLOR());
        g.fill(r);
        g.setColor(Style.DIAL_UNSET_COLOR());
        g.draw(new Line2D.Double(r.x, r.y + r.height / 2.0, r.x + r.width, r.y + r.height / 2.0));
        g.draw(new Rectangle2D.Double(r.x, r.y, r.width - 1, r.height - 1));
        if (x == null) return;
        Path2D.Double p = new Path2D.Double();
        for (int n = 0; n <= x.length; n++)
            {
            double v = x[n % x.length];
            double px = r.x + r.width * n / (double)x.length;
            double py = r.y + r.height / 2.0 - v / 8192.0 * (r.height / 2.0 - 2);
            if (n == 0) p.moveTo(px, py); else p.lineTo(px, py);
            }
        g.setColor(line);
        g.setStroke(new BasicStroke(1.5f));
        g.draw(p);
        }

    static void caption(Graphics2D g, String text, int x, int y)
        {
        if (text == null) return;
        g.setFont(Style.SMALL_FONT());
        g.setColor(Style.TEXT_COLOR());
        g.drawString(text, x, y);
        }

    /** One wave as it will play (normalised, as sent). */
    static final class WaveView extends JComponent implements Updatable
        {
        final NovationPeakWavetable synth;
        final int wave;
        final String label;
        double[] samples;

        WaveView(NovationPeakWavetable synth, int wave, int width, int height, String label)
            {
            this.synth = synth;
            this.wave = wave;
            this.label = label;
            setPreferredSize(new Dimension(width, height));
            setMinimumSize(new Dimension(width / 2, height / 2));
            Model m = synth.getModel();
            m.register(NovationPeakWavetable.dcKey(wave), this);
            for (int h = 1; h <= NovationPeakWavetable.HARMONICS; h++)
                {
                m.register(NovationPeakWavetable.levelKey(wave, h), this);
                m.register(NovationPeakWavetable.phaseKey(wave, h), this);
                }
            }

        public void update(String key, Model model) { samples = null; repaint(); }

        public void paintComponent(Graphics graphics)
            {
            Graphics2D g = (Graphics2D)graphics;
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            if (samples == null) samples = PeakWave.render(NovationPeakWavetable.coefficientsOf(synth.getModel(), wave));
            Rectangle r = new Rectangle(2, label == null ? 2 : 14, getWidth() - 4, getHeight() - (label == null ? 4 : 16));
            caption(g, label, 4, 11);
            paintWave(g, samples, r, Style.ENVELOPE_COLOR());
            }
        }

    /** The five waves mixed as the Peak does at a Manual Shape value (a preview; nothing is sent). */
    static final class ShapeView extends JComponent implements Updatable
        {
        final NovationPeakWavetable synth;
        final double[][] renders = new double[PeakWave.WAVES][];
        int shape = 0;

        ShapeView(NovationPeakWavetable synth, int width, int height)
            {
            this.synth = synth;
            setPreferredSize(new Dimension(width, height));
            Model m = synth.getModel();
            for (int w = 1; w <= PeakWave.WAVES; w++)
                {
                m.register(NovationPeakWavetable.dcKey(w), this);
                for (int h = 1; h <= NovationPeakWavetable.HARMONICS; h++)
                    {
                    m.register(NovationPeakWavetable.levelKey(w, h), this);
                    m.register(NovationPeakWavetable.phaseKey(w, h), this);
                    }
                }
            }

        void setShape(int s) { shape = s; repaint(); }

        public void update(String key, Model model)
            {
            if (key.length() > 1 && Character.isDigit(key.charAt(1))) renders[key.charAt(1) - '1'] = null;
            repaint();
            }

        public void paintComponent(Graphics graphics)
            {
            Graphics2D g = (Graphics2D)graphics;
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            double[] weights = shapeWeights(shape);
            double[] mix = new double[PeakWave.RENDER_LENGTH];
            for (int w = 0; w < PeakWave.WAVES; w++)
                {
                if (weights[w] == 0.0) continue;
                if (renders[w] == null) renders[w] = PeakWave.render(NovationPeakWavetable.coefficientsOf(synth.getModel(), w + 1));
                for (int n = 0; n < mix.length; n++) mix[n] += weights[w] * renders[w][n];
                }
            caption(g, "Shape " + shape + " (wave k alone at 32(k-1); 127 is 31/32 wave 5)", 4, 11);
            paintWave(g, mix, new Rectangle(2, 14, getWidth() - 4, getHeight() - 16), Style.ENVELOPE_COLOR());
            }
        }

    /** A bar per harmonic (keys[i] is harmonic i+1). Drag to draw: one undo step per stroke. */
    static final class HarmonicBars extends JComponent implements Updatable
        {
        final NovationPeakWavetable synth;
        final String[] keys;
        final int min, max;
        final String label;
        int lastIndex = -1, lastValue;

        HarmonicBars(NovationPeakWavetable synth, String[] keys, int min, int max, String label, int width, int height)
            {
            this.synth = synth;
            this.keys = keys;
            this.min = min;
            this.max = max;
            this.label = label;
            setPreferredSize(new Dimension(width, height));
            for (String k : keys) synth.getModel().register(k, this);

            MouseAdapter mouse = new MouseAdapter()
                {
                public void mousePressed(MouseEvent e)
                    {
                    synth.getUndo().push(synth.getModel());
                    synth.getUndo().setWillPush(false);
                    lastIndex = -1;
                    draw(e.getX(), e.getY());
                    }
                public void mouseDragged(MouseEvent e) { draw(e.getX(), e.getY()); }
                public void mouseReleased(MouseEvent e) { synth.getUndo().setWillPush(true); lastIndex = -1; }
                };
            addMouseListener(mouse);
            addMouseMotionListener(mouse);
            }

        Rectangle plot() { return new Rectangle(2, 14, getWidth() - 4, getHeight() - 16); }

        void draw(int x, int y)
            {
            Rectangle r = plot();
            int i = (int)Math.floor((x - r.x) / (double)r.width * keys.length);
            i = Math.max(0, Math.min(keys.length - 1, i));
            double frac = 1.0 - (y - r.y) / (double)r.height;
            int v = (int)Math.round(min + Math.max(0.0, Math.min(1.0, frac)) * (max - min));
            if (lastIndex < 0) set(i, v);
            else
                {
                // Fill the harmonics passed over between two mouse events.
                int a = Math.min(lastIndex, i), b = Math.max(lastIndex, i);
                for (int k = a; k <= b; k++)
                    {
                    double t = b == a ? 1.0 : (k - lastIndex) / (double)(i - lastIndex);
                    set(k, (int)Math.round(lastValue + t * (v - lastValue)));
                    }
                }
            lastIndex = i;
            lastValue = v;
            }

        void set(int i, int v)
            {
            Model m = synth.getModel();
            if (m.get(keys[i], min) != v) m.set(keys[i], v);
            }

        public void update(String key, Model model) { repaint(); }

        public void paintComponent(Graphics graphics)
            {
            Graphics2D g = (Graphics2D)graphics;
            Rectangle r = plot();
            caption(g, label, 4, 11);
            g.setColor(Style.BACKGROUND_COLOR());
            g.fill(r);
            g.setColor(Style.DIAL_UNSET_COLOR());
            g.drawRect(r.x, r.y, r.width - 1, r.height - 1);
            Model m = synth.getModel();
            g.setColor(Style.ENVELOPE_COLOR());
            for (int i = 0; i < keys.length; i++)
                {
                double frac = (m.get(keys[i], min) - min) / (double)(max - min);
                int x0 = r.x + (int)Math.round(r.width * i / (double)keys.length);
                int x1 = r.x + (int)Math.round(r.width * (i + 1) / (double)keys.length);
                int h = (int)Math.round(frac * (r.height - 2));
                if (h > 0) g.fillRect(x0, r.y + r.height - 1 - h, Math.max(1, x1 - x0 - 1), h);
                }
            }
        }
    }
