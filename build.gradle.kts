plugins {
    id("base.java")
    id("base.fabric")
    id("configuration.transitive_jar_in_jar")
    id("via.maven_publish")
}

dependencies {
    implementation(libs.viafabricplus)

    jarInJar(libs.viabedrock) {
        exclude(group = "com.mojang", module = "brigadier")
        exclude(group = "at.yawk.lz4", module = "lz4-java")
        exclude(group = "io.netty")
    }
    jarInJar(libs.minecraftauth) {
        exclude(group = "com.google.code.gson", module = "gson")
    }
    jarInJar(libs.netty.transport.nethernet) {
        exclude(group = "io.netty")
        exclude(group = "org.bouncycastle")
        exclude(group = "dev.opencollab", module = "libdatachannel-java")
    }
    jarInJar(libs.libdatachannel.java.arch.detect)

    // arch-detect depends on libdatachannel-java:0.24.6.0-SNAPSHOT, which floats to the newest build.
    // The Java classes have to come from the same build as the natives bundled in arch-detect, otherwise loading the
    // native library fails with "NoSuchMethodError: create".
    constraints {
        jarInJar("dev.opencollab:libdatachannel-java") {
            version {
                strictly(libs.libdatachannel.java.arch.detect.get().version!!)
            }
        }
    }
}
