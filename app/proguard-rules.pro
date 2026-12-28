-keepattributes JavascriptInterface
-keepclassmembers class com.cydhs.alarm.** {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.cydhs.alarm.MainActivity { *; }
-keep class com.cydhs.alarm.AlarmGuardService { *; }
-keep class com.cydhs.alarm.LocalAssetServer { *; }
