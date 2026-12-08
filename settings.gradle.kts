rootProject.name = "dsh-link"

// The mod compiles against arbor's api from a checkout of arbor (a composite build), so there is
// nothing to publish: -ParborRepo=PATH or ARBOR_REPO=PATH, default ../arbor (or the older ../mc-arbor) next to this repo.
val arborRepo = providers.gradleProperty("arborRepo").orNull ?: System.getenv("ARBOR_REPO")
    ?: (if (file("../arbor").isDirectory) "../arbor" else "../mc-arbor")
includeBuild(arborRepo)
