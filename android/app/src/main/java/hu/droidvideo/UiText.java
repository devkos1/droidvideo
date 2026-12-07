package hu.droidvideo;

import android.content.Context;

final class UiText {
    static boolean english(Context c) {
        String saved = c.getSharedPreferences("ui", 0).getString("language", "");
        return !saved.equals("hu");
    }

    static String choose(Context c, String en, String hu) {
        return english(c) ? en : hu;
    }
}
