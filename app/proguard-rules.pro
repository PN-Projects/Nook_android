# Nook R8 rules. Keep this file minimal; libraries ship their own consumer rules.

# Security (CLAUDE.md rule 2): release builds log nothing. Our code never calls android.util.Log outside the debug
# source set; this strips calls made by libraries as well. Arguments with side effects may still be evaluated.
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
    public static int i(...);
    public static int w(...);
    public static int e(...);
    public static int wtf(...);
    public static int println(...);
}
