# R8 removes the remaining application log calls in distribution builds.
-assumenosideeffects class android.util.Log {
    public static int i(...);
    public static int w(...);
    public static int e(...);
}
-assumenosideeffects interface org.slf4j.Logger {
    public void info(...);
    public void warn(...);
    public void error(...);
}
