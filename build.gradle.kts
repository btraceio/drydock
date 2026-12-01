// Drydock IntelliJ plugin build — v1 ("sessions") on the IntelliJ Platform
// Gradle Plugin 2.x.
//
//   core         = src/main/java          headless core, JBR-21 floor, ZERO
//                                            platform classpath (proven by
//                                            compileCoreJava, not by grep)
//   main         = src/platform/java      plugin glue, compiles against the
//                  src/platform/resources  platform; plugin.xml lives here
//   test         = src/test/java          the core suite (JUnit 5)
//                                            + the platform glue tests
//                                            (BasePlatformTestCase via the
//                                            Vintage engine); the plugin
//                                            configures this task as a
//                                            platform test

import java.io.File
import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("java")
    id("org.jetbrains.intellij.platform") version "2.19.0"
}

group = "io.btrace"
// Release builds override via -Pversion (CI derives it from the pushed v* tag
// so the artifact never has to be rebuilt to change its version); the
// fallback is a development version carrying git provenance (see below).
// gradleProperty (NOT findProperty): findProperty("version") also resolves
// the project's intrinsic version property, which is still "unspecified" at
// this line -- it turned every descriptor's <version> into nothing.
//
// Resolved once, to a String: project.version and the task inputs below share
// that exact value, so a git state that changes mid-build cannot make them
// disagree.
val devVersion: String = providers.gradleProperty("version").orElse(providers.provider {
    // Dev builds (no -Pversion) carry git provenance: 0.1.0+<short-hash>[.dirty],
    // so an installed plugin identifies the exact build it came from. Release
    // builds keep the exact tag version -- a wire contract, not a style choice:
    // the gh-pages publish job refuses to publish a version that does not
    // increase over the one already on the update site, and updatePlugins.xml
    // carries whatever string this version becomes.
    // Semver build metadata is a dot-separated list of identifiers, so "dirty"
    // is its own identifier after the hash. Dirty means tracked modifications,
    // or untracked non-ignored files in the packaged source and resource
    // directories (a new plugin class ships in the zip even though no commit
    // has it); other scratch files and untracked build outputs must not taint
    // every local build's version.
    val base = "0.1.0"
    val checkout = rootDir.canonicalFile
    // Runs git from the Gradle root. A failed command (no git, no commits)
    // yields null, which every caller below treats as "no usable provenance".
    fun git(vararg args: String): String? = try {
        providers.exec {
            commandLine("git", *args)
            workingDir = checkout
        }.standardOutput.asText.get().trim()
    } catch (e: Exception) {
        null
    }
    // git searches parent directories for a repository: a source archive
    // unpacked inside some other checkout would otherwise be stamped with
    // that checkout's HEAD. Only a repository whose top level is this build's
    // root counts (a linked worktree has a .git file, but the same top level).
    val topLevel = git("rev-parse", "--show-toplevel")
    if (topLevel == null || File(topLevel).canonicalFile != checkout) {
        return@provider base
    }
    val hash = git("rev-parse", "--short", "HEAD")?.takeIf { it.isNotEmpty() }
        ?: return@provider base
    val tracked = git("status", "--porcelain", "--untracked-files=no")
        ?: return@provider base
    val untracked = git("ls-files", "--others", "--exclude-standard", "--", "src/platform", "src/main")
        ?: return@provider base
    val dirty = tracked.isNotEmpty() || untracked.isNotEmpty()
    "$base+$hash${if (dirty) ".dirty" else ""}"
}).get()
version = devVersion

// The version feeds patchPluginXml (which stamps the descriptor that goes into
// the zip) but is NOT a declared input of that task: without this, a new commit
// changes the version while Gradle's up-to-date checks keep the previously
// stamped descriptor and the plugin ships under a version whose hash is stale.
// Anchored on the stamping task itself; the copies of its output into the
// main and test resources are anchored too. Jar and zip names embed the
// version, so the packaging tasks already rebuild.
tasks.named("patchPluginXml") {
    inputs.property("drydockVersion", devVersion)
}
listOf("processResources", "processTestResources").forEach { name ->
    tasks.named(name) {
        inputs.property("drydockVersion", devVersion)
    }
}

java {
    toolchain {
        // IntelliJ 2026.3 runs on JBR 25 and its class files are version 69,
        // which a JDK 21 compiler cannot read.
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

sourceSets {
    main {
        java.setSrcDirs(listOf("src/platform/java"))
        resources.setSrcDirs(listOf("src/platform/resources"))
    }
    create("core") {
        java.setSrcDirs(listOf("src/main/java"))
        resources.setSrcDirs(listOf("src/main/resources"))
    }
    // `test` keeps the Gradle default: it extends `main` (the platform
    // glue) and therefore sees core (via main's implementation), the glue
    // classes, and the resolved IDE on its compile classpath. The platform
    // glue tests (BasePlatformTestCase subclasses) live in the same source
    // set as the core suite; the core suite still never touches platform
    // APIs (enforced by the import grep + the pure coreCompileClasspath
    // gates), it merely runs in a JVM that also has them available.
    // An earlier design kept the glue tests in a separate `platformTest`
    // source set driven by a custom testIde entry, but the platform plugin's
    // runtime-fix wiring for such entries is Kotlin-internal to the plugin:
    // a BasePlatformTestCase boot could not resolve the IDE's lib/modules
    // descriptors (NPE creating the app MessageBus), and no external hook
    // reaches it. The standard source set gets the full wiring for free.
}

// The headless core is packaged as its own jar: `main` compiles against it and
// the platform plugin packs it into the plugin zip next to the glue jar.
val coreJar = tasks.register<Jar>("coreJar") {
    archiveBaseName.set("drydock-core")
    archiveVersion.set("")
    from(sourceSets["core"].output)
    // patchPluginXml drops the patched plugin descriptor into EVERY source
    // set's resources output (build/resources/core, .../test, ...); the
    // plugin zip would carry two descriptors (drydock-core.jar + the glue
    // jar) and the Plugin Verifier rejects that structure. The core jar is
    // a library: it must not ship a descriptor.
    exclude("META-INF/plugin.xml")
}

// Lazy file dependency on the core jar (carries the task dependency on
// coreJar; resolved as a FileCollection, a notation DependencyHandler accepts).
val coreJarDependency = files(coreJar.map { it.archiveFile })

configurations {
    // `main` (glue) compiles and runs against the core jar + core's own
    // third-party dependencies; the IntelliJ Platform Gradle plugin adds the
    // resolved IDE and the bundled terminal plugin to `implementation`.
    named("implementation") {
        extendsFrom(configurations["coreImplementation"])
    }
}

dependencies {
    // Structural parsing for the review change graph (tree-sitter) and
    // bounded parsing of task front matter (snakeyaml) — the ONLY third-party
    // dependencies of the headless core. The tree-sitter artifacts are the
    // same versions as app/build.gradle.kts; a missing grammar degrades to
    // the lexical path (GrammarRegistry), it is not an error. snakeyaml is
    // pinned explicitly (not an IntelliJ transitive jar) and is used only
    // through its bounded-load node-composition API, never as an arbitrary
    // object constructor. Declared on the core's own
    // configuration so compileCoreJava's classpath provably holds no platform
    // jar; `main` picks them up transitively and the platform plugin packs
    // them into the plugin zip.
    "coreImplementation"("io.github.bonede:tree-sitter:0.25.3")
    "coreImplementation"("io.github.bonede:tree-sitter-java:0.23.4")
    "coreImplementation"("io.github.bonede:tree-sitter-kotlin:0.3.8.1")
    "coreImplementation"("io.github.bonede:tree-sitter-python:0.23.4")
    "coreImplementation"("io.github.bonede:tree-sitter-javascript:0.23.1")
    "coreImplementation"("io.github.bonede:tree-sitter-typescript:0.23.2")
    "coreImplementation"("io.github.bonede:tree-sitter-go:0.23.3")
    "coreImplementation"("io.github.bonede:tree-sitter-rust:0.23.1")
    "coreImplementation"("io.github.bonede:tree-sitter-c:0.23.2")
    "coreImplementation"("io.github.bonede:tree-sitter-cpp:0.23.4")
    "coreImplementation"("org.yaml:snakeyaml:2.5")

    "implementation"(coreJarDependency)

    // Test suite: JUnit 5 (junit-bom 5.11.4, as in the probe and the app
    // build) plus the Vintage engine so JUnit3-style BasePlatformTestCase
    // tests run on the same task; junit:junit provides the junit.framework
    // TestCase API those tests are compiled against (the IDE distribution
    // ships no junit4 jar).
    "testImplementation"(platform("org.junit:junit-bom:5.11.4"))
    "testImplementation"("org.junit.jupiter:junit-jupiter")
    "testImplementation"("junit:junit:4.13.2")
    // Behavioral tests for the generated pi extensions: the generated
    // TypeScript-stripped JS runs on GraalVM Polyglot's embedded JS engine
    // against a mock pi (there is no node/npm toolchain in this repo).
    // polyglot is the API jar the test code compiles against; js-language is
    // the engine jar. NOT org.graalvm.polyglot:js-community / org.graalvm.js:js
    // -- both are <packaging>pom</packaging> aggregators, and Gradle resolves
    // their .pom FILES onto the test classpath, where the worker JVM's
    // ServiceLoader scan dies opening them (ExceptionInInitializerError in
    // BootstrapLogger). js-language brings regex/truffle transitively.
    // Test-scope ONLY -- the core purity gates must never see it.
    "testImplementation"("org.graalvm.polyglot:polyglot:25.0.4")
    "testImplementation"("org.graalvm.js:js-language:25.0.4")
    "testRuntimeOnly"("org.junit.vintage:junit-vintage-engine")
    "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")

    intellijPlatform {
        // 2026.3 (release build 263.7307.200): its terminal renders agent TUIs
        // (Claude, Codex, Pi) correctly, where 2025.3's did not. since-build
        // follows, so 263. The release build, not an EAP: an EAP build expires
        // and the sandbox IDE then closes itself on start.
        intellijIdeaUltimate("263.7307.200")
        bundledPlugin("org.jetbrains.plugins.terminal")
        // The New task dialog's start-point picker is Git's own (GitRefDialog).
        bundledPlugin("Git4Idea")
        // From 2026.3 VCS classes ship as modules: the core types (Change,
        // ContentRevision, VcsException) in the platform's
        // intellij.platform.vcs.core and .shared, and VcsUtil, ShowDiffAction and the DVCS
        // repository manager in the bundled Version Control plugin. plugin.xml
        // declares the same modules for the runtime classloader.
        bundledPlugin("com.intellij.platform.vcs")
        bundledModule("intellij.platform.vcs.core")
        bundledModule("intellij.platform.vcs.shared")
        bundledModule("intellij.platform.vcs")
        bundledModule("intellij.platform.vcs.impl")
        bundledModule("intellij.platform.vcs.impl.shared")
        bundledModule("intellij.platform.vcs.dvcs.impl")
        // COMPILE-ONLY: com.intellij.diff ships as internal-visibility product
        // modules in 2026.3 (visibility="internal"), so plugin.xml must NOT
        // declare them -- the plugin would be refused at load. The classes
        // are expected to stay reachable at runtime through the public
        // intellij.platform.vcs.impl module, which depends on diff.impl.
        // Whether that holds live is exactly what the spike tests.
        bundledModule("intellij.platform.diff")
        bundledModule("intellij.platform.diff.impl")
        // P3's finding inlays: EditorComponentInlaysUtilKt.insertComponentAfter
        // (Java-callable, needs a non-null renderer factory on 263) lives in
        // this product module. Compile dependency only, exactly like the
        // diff modules above: plugin.xml declares nothing for it, and no
        // Kotlin source set or coroutine dependency is added.
        bundledModule("intellij.platform.collaborationTools.shared")
        // Optional at runtime (plugin.xml): IdeMcpServer routes the IDE's
        // bundled MCP server to each launched agent's worktree.
        bundledPlugin("com.intellij.mcpServer")
        // testFramework declared in the dependencies block is what wires the
        // standard `test` task: BasePlatformTestCase + the full test-runtime
        // environment (sandbox dirs, idea.home.path, the platform classpath)
        // without any custom testIde entry.
        testFramework(TestFrameworkType.Platform)
    }
}

intellijPlatform {
    // Self-signed distribution signing (docs/PluginDistribution.md): the IDE
    // verifies plugins from custom repositories against certificates the
    // user trusts, not against JetBrains CA, so we sign with our own
    // self-signed chain. The convention-named environment variables are what
    // the plugin reads by default; an empty value (GitHub Actions materializes
    // a missing secret as "") must mean "no credentials", not a signing
    // failure, hence the blank filter.
    signing {
        certificateChain.set(providers.environmentVariable("CERTIFICATE_CHAIN").filter { it.isNotBlank() })
        privateKey.set(providers.environmentVariable("PRIVATE_KEY").filter { it.isNotBlank() })
        password.set(providers.environmentVariable("PRIVATE_KEY_PASSWORD").filter { it.isNotBlank() })
    }
    pluginVerification {
        ides {
            recommended()
        }
    }
}

// buildSearchableOptions launches a headless IDE to index the plugin's
// configurable search texts; this plugin has no searchable configurables,
// and the headless instance exits 255 on this host. The task only feeds
// Marketplace search indexing -- disabling it does not affect the plugin zip.
tasks {
    named("buildSearchableOptions") {
        enabled = false
    }
    // The sandbox IDE keeps its own registered-projects list: trying the
    // tool window out must not add scratch repositories to the list the
    // user's real Drydock app and IDE share (~/.drydock/projects.json).
    // Seeding still reads the real app's list, read-only.
    named<JavaExec>("runIde") {
        val sandboxProjects = layout.buildDirectory.file("sandbox-projects/projects.json")
        // drydock.tasksDirectory: same sandbox isolation for the task store's
        // per-user root (T12a), so a sandbox IDE never touches ~/.drydock/tasks.
        val sandboxTasks = layout.buildDirectory.file("sandbox-tasks/tasks")
        jvmArgumentProviders.add(CommandLineArgumentProvider {
            listOf("-Ddrydock.projectsFile=" + sandboxProjects.get().asFile.absolutePath,
                    "-Ddrydock.tasksDirectory=" + sandboxTasks.get().asFile.absolutePath)
        })
    }
}

// The custom distribution channel (docs/PluginDistribution.md): the zip lives
// as a GitHub Release asset, a gh-pages-hosted updatePlugins.xml points at it,
// and the IDE polls that file to offer (and apply) updates. The entry is
// generated from the PATCHED plugin.xml, not from build.gradle.kts: the
// version and since-build the installed IDE compares against are whatever
// patchPluginXml wrote into the descriptor that goes into the zip, and the
// update site can only stay consistent with the artifact it points at if it
// reads exactly that descriptor.
val updatePluginsXml = tasks.register("updatePluginsXml") {
    group = "intellij"
    description = "Generates updatePlugins.xml for the GitHub-hosted plugin repository"
    // patchPluginXml's own staging output (build/tmp/<task>/): the same file
    // the task funnels into the sandbox/resources outputs. Reading the
    // resources copy instead made this task race processResources and fail
    // validation whenever it ran without the rest of the build chain.
    val patchedPluginXml = layout.buildDirectory.file("tmp/patchPluginXml/plugin.xml")
    val siteFile = layout.buildDirectory.file("updateSite/updatePlugins.xml")
    dependsOn(tasks.patchPluginXml)
    inputs.file(patchedPluginXml)
    outputs.file(siteFile)
    doLast {
        val descriptor = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(patchedPluginXml.get().asFile)
        fun requiredElement(tag: String): org.w3c.dom.Element =
            descriptor.getElementsByTagName(tag).item(0) as? org.w3c.dom.Element
                ?: throw GradleException("patched plugin.xml has no <$tag>")
        fun requiredText(tag: String): String =
            requiredElement(tag).textContent.trim().takeIf { it.isNotEmpty() }
                ?: throw GradleException("patched plugin.xml has an empty <$tag>")
        fun requiredAttribute(element: org.w3c.dom.Element, tag: String, attribute: String): String =
            element.getAttributeNode(attribute)?.nodeValue?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw GradleException("patched plugin.xml has no non-empty '$attribute' attribute on <$tag>")

        val pluginId = requiredText("id")
        val version = requiredText("version")
        val sinceBuild = requiredAttribute(requiredElement("idea-version"), "idea-version", "since-build")
        // The artifact name the IDE will download must equal the zip the
        // release job uploads; both derive from rootProject.name + version.
        val zip = "${rootProject.name}-$version.zip"
        val url = "https://github.com/btraceio/drydock/releases/download/v$version/$zip"
        fun xmlEscape(value: String): String = buildString {
            value.forEach { character ->
                when (character) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '\"' -> append("&quot;")
                    '\'' -> append("&apos;")
                    else -> append(character)
                }
            }
        }
        siteFile.get().asFile.parentFile.mkdirs()
        siteFile.get().asFile.writeText(
            """<?xml version="1.0" encoding="UTF-8"?>
            |<plugins>
            |  <plugin id="${xmlEscape(pluginId)}" url="${xmlEscape(url)}" version="${xmlEscape(version)}">
            |    <idea-version since-build="${xmlEscape(sinceBuild)}"/>
            |  </plugin>
            |</plugins>
            |""".trimMargin()
        )
    }
}

/**
 * Host-isolation contract for every test task (same as app/build.gradle.kts
 * and the probe build): the git integration tests must not inherit the
 * developer's global git config (signing agents, hooks) or every fixture
 * commit becomes a host problem. GIT_CONFIG_* env injection overrides file
 * config (global/local) but is itself overridden by an explicit `-c`, so it
 * cannot mask a test that deliberately enables signing. Set for the whole
 * JVM, so every spawned git child inherits it.
 *
 * The pinned fixture identity matters as much as the isolation: with user.*
 * unset, git auto-detects the committer (getpwuid + a hostname lookup) for
 * every reflog write, and on a host whose hostname does not resolve that
 * costs ~5s per spawned git child — three children per `worktree add` —
 * which trips the 15s command timeout and fails the worktree tests
 * (btraceio--drydock/main/drydock-intellij/
 * find-git-worktree-timeout-root-cause-ident-hostname-lookup). Losing this
 * block re-times-out the worktree tests.
 */
fun Test.withGitHostIsolation() {
    val isolatedGlobalGitConfig = temporaryDir.resolve("global-gitconfig")
    environment("GIT_CONFIG_GLOBAL", isolatedGlobalGitConfig.absolutePath)
    environment("GIT_CONFIG_COUNT", "3")
    environment("GIT_CONFIG_KEY_0", "commit.gpgsign")
    environment("GIT_CONFIG_VALUE_0", "false")
    environment("GIT_CONFIG_KEY_1", "user.name")
    environment("GIT_CONFIG_VALUE_1", "Drydock Fixture")
    environment("GIT_CONFIG_KEY_2", "user.email")
    environment("GIT_CONFIG_VALUE_2", "fixture@drydock.invalid")
    doFirst {
        isolatedGlobalGitConfig.parentFile.mkdirs()
        isolatedGlobalGitConfig.writeText("")
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    // JBR 25 is the floor for IntelliJ 2026.3: the extracted core must not use
    // anything newer, or the port silently depends on a runtime the IDE can
    // never provide.
    options.release.set(25)
}

tasks.test {
    // The IntelliJ Platform Gradle Plugin preconfigures the standard `test`
    // task as a PLATFORM test (sandbox classpath, instrumented test code,
    // JBR launcher, system properties like
    // java.system.class.loader=PathClassLoader): BasePlatformTestCase
    // subclasses in this source set need exactly that. An earlier design
    // reverted the takeover so the core suite would run platform-free in a
    // separate task; the suites are merged now (see the sourceSets comment)
    // and the takeover stays.
    useJUnitPlatform()
    withGitHostIsolation()
    // A platform test starts the real DrydockPluginService, which seeds and
    // follows the shared projects list. Without this it seeded the user's
    // real ~/.drydock/projects.json from their app's state.
    val testProjects = layout.buildDirectory.file("test-projects/projects.json")
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        listOf("-Ddrydock.projectsFile=" + testProjects.get().asFile.absolutePath)
    })
    // The task store's per-user root is redirected the same way (T12a): the
    // real DrydockPluginService the platform tests start owns a task service,
    // and it must never touch the developer's ~/.drydock/tasks.
    val testTasks = layout.buildDirectory.file("test-tasks/tasks")
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        listOf("-Ddrydock.tasksDirectory=" + testTasks.get().asFile.absolutePath)
    })
    // The IDE's restClient plugin bundles its own older GraalJS
    // (intellij.libraries.graalvm.js.jar). On the platform test classpath it
    // shadows the pinned polyglot test dependency: truffle 25.0.4 engine
    // classes then fail to define against the old jar's Shape
    // (sealed-subclass check) and every polyglot behavioral test aborts with
    // IncompatibleClassChangeError. The platform suite never uses the
    // bundled engine; the behavioral tests need exactly the pinned one.
    classpath = classpath.filter { !it.name.startsWith("intellij.libraries.graalvm.js") }
    // Truffle's multi-release sanity check reads the engine jar's manifest
    // through the caller's classloader; the platform test worker's
    // PathClassLoader does not surface jar manifests, so the check fails
    // even though the pinned jars are the unmodified official artifacts.
    // Disable the heuristic -- the real sealed-hierarchy conflict it also
    // guards against is already handled by the classpath filter above.
    jvmArgs("-Dpolyglotimpl.DisableMultiReleaseCheck=true")
}
