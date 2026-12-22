// Desktop stand-in for the phone app: serves the real viewer and the real
// stream server code with a synthetic circuit board, so you can try the viewer
// (and test changes to it) without a phone.  Run:  gradle run
plugins {
    kotlin("jvm") version "2.0.21"
    application
}
repositories { mavenCentral() }
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
sourceSets {
    main {
        kotlin.srcDir("../../android/app/src/main/java/dev/jishnu/microscope/server")
    }
}
application {
    mainClass.set("MockPhoneKt")
    applicationDefaultJvmArgs = listOf("-Dviewer=" + rootDir.resolve("../../viewer/index.html").canonicalPath)
}
tasks.named<JavaExec>("run") { standardInput = System.`in` }
