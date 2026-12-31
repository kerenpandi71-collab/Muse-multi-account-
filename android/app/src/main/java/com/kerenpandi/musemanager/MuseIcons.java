package com.kerenpandi.musemanager;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

/**
 * Aset ikon Muse Manager, digambar sendiri dengan Canvas/Path.
 * Warna datar satu warna (tanpa gradasi, tanpa gambar unduhan):
 * garis tebal ujung bulat supaya terbaca jelas di DPI 360.
 * Koordinat dirancang di kotak 24x24 lalu diskalakan ke bounds.
 */
public final class MuseIcons {
    public static final int PROFIL = 1;    // orang: kepala + bahu
    public static final int AGENT = 2;     // robot sederhana
    public static final int TERMINAL = 3;  // >_
    public static final int LOG = 4;       // garis-garis catatan
    public static final int PLAY = 5;      // segitiga mulai
    public static final int STOP = 6;      // kotak berhenti
    public static final int SEMBUNYI = 7;  // mata dicoret
    public static final int RUANG = 8;     // dua layar / ruang kerja
    public static final int RUMAH = 9;     // rumah (desain pengguna: Profil)
    public static final int CARI = 10;     // kaca pembesar (Agent)
    public static final int MATAHARI = 11; // matahari (Log)

    private MuseIcons() {}

    /** Ikon siap pakai sebagai compound drawable tombol / ImageView. */
    public static Drawable icon(int kind, int color, int sizePx) {
        Drawable d = new IconDrawable(kind, color);
        d.setBounds(0, 0, sizePx, sizePx);
        return d;
    }

    private static final class IconDrawable extends Drawable {
        private final int kind;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int alpha = 255;

        IconDrawable(int kind, int color) {
            this.kind = kind;
            paint.setColor(color);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override public void draw(Canvas canvas) {
            Rect b = getBounds();
            float s = Math.min(b.width(), b.height()) / 24f;
            if (s <= 0) return;
            paint.setStrokeWidth(2.1f * s);
            paint.setAlpha(alpha);
            canvas.save();
            canvas.translate(b.left + (b.width() - 24f * s) / 2f,
                    b.top + (b.height() - 24f * s) / 2f);
            canvas.scale(s, s);
            switch (kind) {
                case PROFIL: drawProfil(canvas); break;
                case AGENT: drawAgent(canvas); break;
                case TERMINAL: drawTerminal(canvas); break;
                case LOG: drawLog(canvas); break;
                case PLAY: drawPlay(canvas); break;
                case STOP: drawStop(canvas); break;
                case SEMBUNYI: drawSembunyi(canvas); break;
                case RUANG: drawRuang(canvas); break;
                case RUMAH: drawRumah(canvas); break;
                case CARI: drawCari(canvas); break;
                case MATAHARI: drawMatahari(canvas); break;
                default: drawProfil(canvas); break;
            }
            canvas.restore();
        }

        private Path path(float... pts) {
            Path p = new Path();
            p.moveTo(pts[0], pts[1]);
            for (int i = 2; i + 1 < pts.length; i += 2) p.lineTo(pts[i], pts[i + 1]);
            return p;
        }

        private void dot(Canvas c, float x, float y) {
            Paint.Style old = paint.getStyle();
            paint.setStyle(Paint.Style.FILL);
            c.drawCircle(x, y, 1.35f, paint);
            paint.setStyle(old);
        }

        // Kepala lingkaran + bahu lengkung.
        private void drawProfil(Canvas c) {
            c.drawCircle(12f, 8f, 4f, paint);
            Path bahu = new Path();
            bahu.moveTo(4f, 20.5f);
            bahu.cubicTo(4f, 16.5f, 7.5f, 14.5f, 12f, 14.5f);
            bahu.cubicTo(16.5f, 14.5f, 20f, 16.5f, 20f, 20.5f);
            c.drawPath(bahu, paint);
        }

        // Kepala kotak membulat, antena, dua mata, mulut garis.
        private void drawAgent(Canvas c) {
            c.drawLine(12f, 3f, 12f, 6.5f, paint);
            dot(c, 12f, 2.6f);
            c.drawRoundRect(new RectF(4f, 6.5f, 20f, 19f), 3.5f, 3.5f, paint);
            c.drawLine(4f, 11f, 2.2f, 11f, paint);
            c.drawLine(20f, 11f, 21.8f, 11f, paint);
            dot(c, 8.8f, 11.8f);
            dot(c, 15.2f, 11.8f);
            c.drawLine(9f, 15.8f, 15f, 15.8f, paint);
            c.drawLine(9f, 19f, 9f, 21.5f, paint);
            c.drawLine(15f, 19f, 15f, 21.5f, paint);
        }

        // Kotak terminal dengan > dan garis bawah _.
        private void drawTerminal(Canvas c) {
            c.drawRoundRect(new RectF(3f, 4.5f, 21f, 19.5f), 2.5f, 2.5f, paint);
            c.drawPath(path(7f, 9f, 11f, 12f, 7f, 15f), paint);
            c.drawLine(13f, 15.5f, 17.5f, 15.5f, paint);
        }

        // Tiga garis catatan dengan titik di kiri.
        private void drawLog(Canvas c) {
            dot(c, 5f, 7f);
            dot(c, 5f, 12f);
            dot(c, 5f, 17f);
            c.drawLine(9f, 7f, 20f, 7f, paint);
            c.drawLine(9f, 12f, 17f, 12f, paint);
            c.drawLine(9f, 17f, 19f, 17f, paint);
        }

        private void drawPlay(Canvas c) {
            Paint.Style old = paint.getStyle();
            paint.setStyle(Paint.Style.FILL);
            Path p = path(8f, 5f, 19f, 12f, 8f, 19f);
            p.close();
            c.drawPath(p, paint);
            paint.setStyle(old);
        }

        private void drawStop(Canvas c) {
            Paint.Style old = paint.getStyle();
            paint.setStyle(Paint.Style.FILL);
            c.drawRoundRect(new RectF(6f, 6f, 18f, 18f), 2f, 2f, paint);
            paint.setStyle(old);
        }

        // Mata dengan coretan miring: panel disembunyikan.
        private void drawSembunyi(Canvas c) {
            Path mata = new Path();
            mata.moveTo(2.5f, 12f);
            mata.cubicTo(6f, 6f, 18f, 6f, 21.5f, 12f);
            mata.cubicTo(18f, 18f, 6f, 18f, 2.5f, 12f);
            mata.close();
            c.drawPath(mata, paint);
            c.drawCircle(12f, 12f, 3f, paint);
            c.drawLine(4f, 20f, 20f, 4f, paint);
        }

        // Layar besar di belakang, layar kecil di depan kanan bawah.
        private void drawRuang(Canvas c) {
            c.drawRoundRect(new RectF(3f, 4f, 17f, 16f), 2f, 2f, paint);
            c.drawRoundRect(new RectF(11f, 11f, 21f, 20f), 2f, 2f, paint);
        }

        private void drawRumah(Canvas c) {
            c.drawPath(path(4f, 11f, 12f, 4f, 20f, 11f), paint);
            c.drawPath(path(6.5f, 9.5f, 6.5f, 20f, 17.5f, 20f, 17.5f, 9.5f), paint);
        }

        private void drawCari(Canvas c) {
            c.drawCircle(10.5f, 10.5f, 6f, paint);
            c.drawLine(15f, 15f, 20.5f, 20.5f, paint);
        }

        private void drawMatahari(Canvas c) {
            c.drawCircle(12f, 12f, 4.5f, paint);
            for (int i = 0; i < 8; i++) {
                double a = i * Math.PI / 4;
                c.drawLine(12f + (float) (6.5 * Math.cos(a)),
                        12f + (float) (6.5 * Math.sin(a)),
                        12f + (float) (9.5 * Math.cos(a)),
                        12f + (float) (9.5 * Math.sin(a)), paint);
            }
        }

        @Override public void setAlpha(int a) { alpha = a; invalidateSelf(); }
        @Override public void setColorFilter(ColorFilter cf) {
            paint.setColorFilter(cf);
            invalidateSelf();
        }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        @Override public int getIntrinsicWidth() { return getBounds().width(); }
        @Override public int getIntrinsicHeight() { return getBounds().height(); }
    }
}
