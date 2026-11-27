# The web app calls these by name.
-keepclassmembers class app.kimem.tablet.Bridge {
    @android.webkit.JavascriptInterface <methods>;
}
-dontwarn org.slf4j.**
-dontwarn org.bouncycastle.**
-keep class org.bouncycastle.crypto.signers.Ed25519Signer { *; }
