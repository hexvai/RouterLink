package com.routerlink.app;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

/** Animated splash: logo scales/fades in, title rises, then Home. */
public class SplashActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_splash);

        ImageView logo = findViewById(R.id.splashLogo);
        TextView title = findViewById(R.id.splashTitle);
        TextView tagline = findViewById(R.id.splashTagline);
        View bar = findViewById(R.id.splashBar);

        logo.setAlpha(0f);
        logo.setScaleX(0.7f);
        logo.setScaleY(0.7f);
        logo.animate().alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(650)
                .setInterpolator(new android.view.animation.OvershootInterpolator(1.4f))
                .start();

        title.setAlpha(0f);
        title.setTranslationY(36f);
        title.animate().alpha(1f).translationY(0f)
                .setStartDelay(220).setDuration(520)
                .setInterpolator(new android.view.animation.DecelerateInterpolator())
                .start();

        tagline.setAlpha(0f);
        tagline.setTranslationY(24f);
        tagline.animate().alpha(1f).translationY(0f)
                .setStartDelay(400).setDuration(520)
                .setInterpolator(new android.view.animation.DecelerateInterpolator())
                .start();

        bar.setScaleX(0f);
        bar.animate().scaleX(1f).setStartDelay(350).setDuration(800)
                .setInterpolator(new android.view.animation.DecelerateInterpolator())
                .start();

        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            startActivity(new Intent(this, MainActivity.class));
            overridePendingTransition(android.R.anim.fade_in,
                    android.R.anim.fade_out);
            finish();
        }, 1400);
    }
}
