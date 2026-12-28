# Run by app_process from the APK as the shell user (SimControl): its main is called by name.
-keep class com.efira.app.modem.SimHelper { public static void main(java.lang.String[]); }
# Run by app_process from the APK as the shell user (ServiceModeWindow): keeps Samsung's service mode on a virtual display.
-keep class com.efira.app.modem.shizuku.ServiceModeHelper { public static void main(java.lang.String[]); }
# Run by app_process from the APK as the shell user (SamsungSilentLog): authorises Samsung's Silent log once.
-keep class com.efira.app.modem.shizuku.SamsungOtpHelper { public static void main(java.lang.String[]); }
# Run by app_process from the APK as the shell user (PixelLogSource): takes a Pixel's modem log out of bug reports.
-keep class com.efira.app.modem.pixel.PixelLogHelper { public static void main(java.lang.String[]); }
