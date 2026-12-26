plugins {
    `java-library`
    alias(libs.plugins.protobuf)
}

repositories {
    mavenCentral()
}

dependencies {
    api(libs.protobuf.java)
    implementation(libs.lz4.java)
    // Shipped by the Minecraft/Fabric runtime, so it must not be bundled into the mod jar.
    compileOnly(libs.slf4j.api)
    compileOnly(libs.netty.all)

    testImplementation(libs.junit.jupiter)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testRuntimeOnly(libs.slf4j.api)
    testImplementation(libs.netty.all)
}

sourceSets.test { java.srcDir(rootProject.file("litmus-server/core/src/test/java")) }
sourceSets.main {
    java.srcDir(rootProject.file("litmus-server/core/src/main/java"))
    proto {
        srcDir(rootProject.file("proto"))
    }
}

protobuf {
    protoc {
        artifact = libs.protoc.get().toString()
    }
}

tasks.test {
    useJUnitPlatform()
}
