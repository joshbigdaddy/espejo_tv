package com.espejotv.mirror;

import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;

/** Carta para juzgar nitidez en la tele mientras el Miracast del sistema está activo. */
public class SharpnessActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        View chart = new View(this) {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

            @Override
            protected void onDraw(Canvas canvas) {
                int w = getWidth();
                int h = getHeight();
                int[] colors = new int[] {
                        Color.WHITE, Color.YELLOW, Color.CYAN, Color.GREEN,
                        Color.MAGENTA, Color.RED, Color.BLUE, Color.BLACK
                };
                float bar = w / (float) colors.length;
                for (int i = 0; i < colors.length; i++) {
                    paint.setColor(colors[i]);
                    canvas.drawRect(i * bar, 0, (i + 1) * bar, h * 0.28f, paint);
                }
                paint.setColor(Color.parseColor("#10140F"));
                canvas.drawRect(0, h * 0.28f, w, h, paint);
                paint.setColor(Color.parseColor("#C6F54E"));
                paint.setTextAlign(Paint.Align.LEFT);
                float y = h * 0.40f;
                float[] sizes = new float[] {18f, 28f, 42f, 64f};
                for (int i = 0; i < sizes.length; i++) {
                    paint.setTextSize(sizes[i] * getResources().getDisplayMetrics().scaledDensity);
                    canvas.drawText("Hamburgefonts " + (int) sizes[i], w * 0.06f, y, paint);
                    y += paint.getTextSize() * 1.35f;
                }
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(Math.max(2f, w * 0.004f));
                canvas.drawCircle(w * 0.78f, h * 0.72f, Math.min(w, h) * 0.12f, paint);
                canvas.drawCircle(w * 0.78f, h * 0.72f, Math.min(w, h) * 0.06f, paint);
                paint.setStyle(Paint.Style.FILL);
                paint.setTextSize(16f * getResources().getDisplayMetrics().scaledDensity);
                paint.setColor(Color.parseColor("#E8F2E4"));
                canvas.drawText("Toca para cerrar", w * 0.06f, h * 0.92f, paint);
            }
        };
        chart.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        setContentView(chart);
    }
}
