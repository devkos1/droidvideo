package hu.droidvideo;

import android.content.Context;
import java.util.Locale;

final class UiText {
    static boolean english(Context c) {
        String saved = c.getSharedPreferences("ui", 0).getString("language", "");
        if (!saved.isEmpty()) return saved.equals("en");
        return !Locale.getDefault().getLanguage().equalsIgnoreCase("hu");
    }

    static String choose(Context c, String en, String hu) {
        return english(c) ? en : hu;
    }
}
