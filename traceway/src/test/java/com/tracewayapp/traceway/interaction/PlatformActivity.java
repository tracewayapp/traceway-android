package com.tracewayapp.traceway.interaction;

import android.app.Activity;
import android.os.Bundle;
import android.view.Menu;
import android.view.MenuItem;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * An activity with the platform's action bar (no AppCompat) and three items in its overflow menu. In Java, as
 * {@link Activity} is: Android calls {@code onMenuOpened} with a null menu when the overflow opens, which a Kotlin
 * override of that method cannot declare.
 */
public class PlatformActivity extends Activity {
    /** What {@code onMenuOpened} was called with: the feature, and "null" or "menu". */
    public final List<String> opened = new ArrayList<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        setTheme(android.R.style.Theme_Material_Light_DarkActionBar);
        super.onCreate(savedInstanceState);
        TextView text = new TextView(this);
        text.setText("Orders");
        setContentView(text);
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        for (String title : new String[] {"Settings", "Help", "Sign out"}) {
            menu.add(title).setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
        }
        return true;
    }

    @Override
    public boolean onMenuOpened(int featureId, Menu menu) {
        opened.add(featureId + ":" + (menu == null ? "null" : "menu"));
        return super.onMenuOpened(featureId, menu);
    }
}
