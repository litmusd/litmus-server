plugins {
    alias(libs.plugins.fabric.loom)
}

base {
    archivesName.set("litmus-server-fabric")
}

repositories {
    maven("https://api.modrinth.com/maven") {
        name = "Modrinth"
    }
    mavenCentral()
}

dependencies {
    minecraft(libs.minecraft)
    mappings(loom.officialMojangMappings())
    modImplementation(libs.fabric.loader)
    modImplementation(libs.fabric.api)

    implementation(project(":core"))
    include(project(":core"))
    include(libs.protobuf.java)
    include(libs.lz4.java)

    // Optional at runtime: the mod must load and stay usable without Carpet installed.
    modCompileOnly(libs.carpet)
    // Development runtime only, so `runServer` can actually spawn fake players.
    modRuntimeOnly(libs.carpet)
}

sourceSets.main {
    java.srcDir(rootProject.file("litmus-server/fabric/src/main/java"))
    resources.srcDir(rootProject.file("litmus-server/fabric/src/main/resources"))
}

loom {
    serverOnlyMinecraftJar()
}

tasks.processResources {
    val props =
        mapOf(
            "version" to project.version.toString(),
            "minecraft_version" to libs.versions.minecraft.get(),
            "loader_version" to
                libs.versions.fabric.loader
                    .get(),
        )
    inputs.properties(props)

    filesMatching("fabric.mod.json") {
        expand(props)
    }
}
