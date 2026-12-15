plugins { application }

java { toolchain.languageVersion.set(JavaLanguageVersion.of(21)) }
application { mainClass.set("LocalPeer") }

dependencies {
    implementation("javax.sip:jain-sip-ri:1.3.0-91") { isTransitive = false }
    implementation("javax.sip:jain-sip-api:1.2.1.4")
    implementation("org.slf4j:log4j-over-slf4j:2.0.17")
    runtimeOnly("org.slf4j:slf4j-nop:2.0.17")
}
