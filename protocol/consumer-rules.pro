# The server sends BinderContainer inside a Bundle, so the receiving app looks the class and its CREATOR up by name.
-keepnames class moe.shizuku.api.BinderContainer
-keepclassmembers class moe.shizuku.api.BinderContainer {
    public static final android.os.Parcelable$Creator CREATOR;
}
