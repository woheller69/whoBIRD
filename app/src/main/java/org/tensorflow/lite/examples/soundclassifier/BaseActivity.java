package org.tensorflow.lite.examples.soundclassifier;

import android.content.SharedPreferences;
import android.os.Bundle;

import androidx.appcompat.app.AppCompatActivity;
import androidx.preference.PreferenceManager;

public class BaseActivity extends AppCompatActivity {
    private static GeoClassifier geoClassifier;
    static SoundClassifier soundClassifier;
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LabelFactory.initialize(getApplicationContext());
        LocationHelper.setupLocationListener(getApplicationContext());

        if (soundClassifier == null) {
            soundClassifier = new SoundClassifier(getApplicationContext(), new SoundClassifier.Options());
        }

        if (geoClassifier == null) {
            geoClassifier = new GeoClassifier(getApplicationContext(), new GeoClassifier.Options());
        }
        applyTheme();
    }

    protected void applyTheme() {
        SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(this);
        boolean highContrastTheme = sharedPreferences.getBoolean("theme", false);

        if (highContrastTheme) {
            setTheme(R.style.AppThemeHighContrast);
        } else {
            setTheme(R.style.AppTheme);
        }
    }
}
