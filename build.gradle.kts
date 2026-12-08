// dsh-link: Arbor mod that talks to dsh-api. Same compiler rules as arbor: --release 21,
// -Xlint:all -Werror, reproducible jar. No third-party dependencies (HTTP is java.net.http, JSON is
// hand-written), and no test framework: unit tests are a plain main (test/), run by `unitTest`.
plugins { java }

sourceSets {
    main {
        java.setSrcDirs(listOf("src"))
        resources.setSrcDirs(listOf("resources"))
    }
    test {
        java.setSrcDirs(listOf("test"))
        resources.setSrcDirs(emptyList<String>())
    }
}

// Substituted by the included arbor build (settings.gradle.kts).
dependencies {
    compileOnly("dev.danielstephenson.arbor:api")
    testImplementation("dev.danielstephenson.arbor:api")
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(21)
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
}

tasks.jar {
    archiveFileName.set("dsh-link.jar")
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

tasks.register<JavaExec>("unitTest") {
    group = "verification"
    description = "Runs the plain-main unit tests (JSON, backoff, bounded queue, API client)."
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("dev.danielstephenson.arbor.dshlink.UnitTests")
}
