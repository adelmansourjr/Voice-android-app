package com.example.voice.ads

// this object groups the ad mob identifiers used in the app
// i wrote this as a small single source of truth for testing ids and for easy replacement later
// this design reduces accidental scattering of raw strings across the codebase, and it makes it explicit where to change ids when preparing a release build
object AdMobIds {

    // test app id provided by google for development and local testing
    // replace this value with the production app id at release time
    const val TEST_APP_ID = "ca-app-pub-3940256099942544~3347511713"

    // test native ad unit id provided by google for native advanced ad layout testing
    // using a named constant allows the ad composable to default to a test id while allowing override for experiments or production
    const val TEST_NATIVE_AD_UNIT_ID = "ca-app-pub-3940256099942544/2247696110"

}
