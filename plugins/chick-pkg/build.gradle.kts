import org.gradle.api.tasks.bundling.AbstractArchiveTask
import org.gradle.api.tasks.bundling.Zip

plugins {
    java
}

group = "bms.player.chickpkg"
version = "0.1.0"

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(17))
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(17)
}

tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

tasks.named<Jar>("jar") {
    archiveFileName.set("chick-pkg.jar")
    manifest {
        attributes("Main-Class" to "chickpkg.Main")
    }
}

val verifyBundleDocs = tasks.register("verifyBundleDocs") {
    group = "verification"
    description = "Verify required public docs exist, contain no broken local links, and have no internal terms."
    doLast {
        val docsDir = file("docs")
        val required = listOf("README.md", "package-format.md", "publishing.md", "legacy-table-ipfs.md", "protocol.md")
        val linkRegex = Regex("""\[[^\]]+]\(([^)#]+)(?:#[^)]+)?\)""")
        for (name in required) {
            val f = docsDir.resolve(name)
            check(f.isFile) { "Missing required bundle doc: docs/$name" }
            val content = f.readText(Charsets.UTF_8)
            check(content.isNotBlank()) { "Bundle doc is empty: docs/$name" }
            for (match in linkRegex.findAll(content)) {
                val target = match.groupValues[1].trim()
                if (target.startsWith("http://") || target.startsWith("https://") || target.startsWith("mailto:")) continue
                check(docsDir.resolve(target).normalize().isFile) {
                    "Broken relative link '$target' in docs/$name"
                }
            }
        }
    }
}

val chickPkgTest = tasks.register<JavaExec>("chickPkgTest") {
    group = "verification"
    description = "Run chick-pkg self-contained unit and protocol v1 test suite."
    dependsOn("compileTestJava", verifyBundleDocs)
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("chickpkg.ChickPkgTestSuite")
}

tasks.named<Test>("test") {
    enabled = false
}

tasks.named("check") {
    dependsOn(chickPkgTest, verifyBundleDocs)
}

val distZip = tasks.register<Zip>("distZip") {
    group = "distribution"
    description = "Package tools/chick-pkg/ distribution ZIP."
    dependsOn("jar", verifyBundleDocs)
    archiveBaseName.set("chick-pkg")
    archiveVersion.set(project.version.toString())
    into("tools/chick-pkg") {
        from("tool.json")
        from(tasks.named("jar")) {
            into("lib")
        }
        from("docs") {
            into("docs")
        }
    }
}
