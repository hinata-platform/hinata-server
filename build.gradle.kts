import org.apache.tools.ant.filters.ReplaceTokens
import org.springframework.boot.gradle.plugin.SpringBootPlugin

plugins {
    java
    id("org.springframework.boot") version "4.2.0"
}

group = "com.ahmadre"
version = "1.0.0"
description = "Hinata - open source, self-hosted project management server"

// Pin the main class explicitly so it never depends on classpath-scan timing.
// With the configuration cache enabled, auto-detection can cache an empty result
// when the classes dir is momentarily missing HinataServerApplication.class,
// causing bootRun to fail with "Main class name has not been configured".
springBoot {
    mainClass.set("com.ahmadre.hinata.HinataServerApplication")
}

// --- Pinned versions for dependencies not governed by the Spring Boot BOM ---
val bucket4jVersion = "8.10.1"
val minioVersion = "9.0.4"
val azureStorageBlobVersion = "12.37.2"
val openpdfVersion = "4.0.0"
// PDF *rasterizing* (first-page thumbnails). openpdf above writes PDFs and
// cannot render them; PDFBox is the mature reader/renderer for that side.
val pdfboxVersion = "3.0.8"
// Office documents (.docx / .xlsx) for the single-issue export. A heavy
// dependency by any measure — POI plus its transitives is several megabytes —
// and one with a real CVE history (XML-parsing and zip-bomb classes of issue in
// the OOXML side). Taken deliberately: the alternative for .docx is Jira's, an
// HTML body served as application/msword, which Word opens and LibreOffice and
// Google Docs do not, and which produces garbage the moment anyone edits it.
// Belongs in dependency monitoring; keep it current rather than pinned old.
val poiVersion = "6.0.0"
val springdocScalarVersion = "3.2.1"
// OpenFLE encrypts the secret fields in MongoDB (TOTP secrets, passwords, tokens).
val openfleVersion = "1.1.0"
// Spring AI provides the MCP (Model Context Protocol) server: it embeds the
// official io.modelcontextprotocol Java SDK and auto-configures the WebMVC
// Streamable-HTTP transport + @McpTool/@McpResource/@McpPrompt scanning. Spring
// AI 2.1 requires Spring Boot 4.2 / Spring Framework 7 (our stack). Its artifacts
// are NOT governed by the Spring Boot BOM, so its own BOM is imported below —
// exactly the pattern already used for the Testcontainers BOM.
val springAiVersion = "2.1.0"
// ArchUnit: the module boundaries of the time-tracking / availability / billing
// packages are a rule the compiler cannot state, so a test states it. Test-only.
val archunitVersion = "1.5.1"
// Inbound e-mail ingest: convert HTML mail bodies into clean Markdown (the format
// Issue.description stores and the app renders). flexmark-html2md-converter brings
// jsoup transitively (used to strip <style>/<script>/<head> before conversion).
val flexmarkVersion = "0.64.8"
// flexmark 0.64.8 resolves jsoup 1.15.x; force a current release to clear known
// jsoup parser CVEs (we never render the HTML, but keep the transitive graph clean).
val jsoupVersion = "1.24.1"
// Override the Bouncy Castle version pulled in transitively by
// spring-security-saml2 / OpenSAML. The BOM pins 1.78.1, which is affected by a
// covert timing channel (GHSA-p93r-85wp-75v3) and an LDAP injection
// (GHSA-c3fc-8qff-9hwx); 1.84 fixes both.
val bouncyCastleVersion = "1.87"
// OkHttp 5 is published as a Kotlin-multiplatform module; Gradle's module
// metadata resolves the plain `okhttp` coordinate to its JVM variant
// (okhttp-jvm). Kept on the same release MinIO 9 declares.
val okhttpVersion = "5.5.1"

// Public suffix list for trusted mail senders (HIN-181): a sender may be trusted by
// its domain, never by "co.uk". MinIO brings it anyway; declared because the code
// uses it directly.
val guavaVersion = "33.8.0-jre"
// iCalendar (RFC 5545) for the shared ics package: holiday imports and calendar
// subscriptions read external calendars through it. Only its recurrence engine
// (Recur) is used; the package documentation of com.ahmadre.hinata.ics says why
// its builder and model are not.
val ical4jVersion = "4.5.0"
// Public holiday rules for every country and its regions (availability package):
// a new instance starts with the holidays of where it runs, and every calendar
// that follows a region fills each year without anybody importing it.
// Apache 2.0; the Jackson module matches Boot 4's Jackson 3.
val jollydayVersion = "2.24.0"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    mavenCentral()
    // OpenSAML 5 (required by spring-boot-starter-security-saml2) is not on Maven
    // Central; it is published to the Shibboleth releases repository.
    maven {
        name = "shibboleth-releases"
        url = uri("https://build.shibboleth.net/maven/releases/")
        mavenContent { releasesOnly() }
    }
}

dependencies {
    // Import the Spring Boot dependency BOM (equivalent to spring-boot-starter-parent).
    // The annotation-processor configurations are resolved independently and do not
    // extend `implementation`, so the BOM must be applied to them too — otherwise the
    // BOM-managed Lombok version cannot be resolved.
    implementation(platform(SpringBootPlugin.BOM_COORDINATES))
    annotationProcessor(platform(SpringBootPlugin.BOM_COORDINATES))
    testAnnotationProcessor(platform(SpringBootPlugin.BOM_COORDINATES))

    // Spring AI BOM — governs the MCP server starter + the MCP Java SDK versions.
    // Applied to the annotation-processor configs too so any generated config
    // metadata resolves consistently (mirrors the Spring Boot BOM handling above).
    implementation(platform("org.springframework.ai:spring-ai-bom:$springAiVersion"))
    annotationProcessor(platform("org.springframework.ai:spring-ai-bom:$springAiVersion"))

    // Web / data / platform starters
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-data-mongodb")
    implementation("com.ahmadre.openfle:openfle-spring-boot-starter:$openfleVersion")
    implementation("com.ahmadre.openfle:openfle-openbao:$openfleVersion")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-mail")
    // HTML e-mail templating (transactional account & notification mails)
    implementation("org.springframework.boot:spring-boot-starter-thymeleaf")
    // Inbound e-mail ingest: HTML mail body -> Markdown (brings jsoup transitively)
    implementation("com.vladsch.flexmark:flexmark-html2md-converter:$flexmarkVersion")
    // Markdown -> Lexical JSON (RichTextService): tables and strikethrough already
    // arrive with the converter above; task lists are their own extension.
    implementation("com.vladsch.flexmark:flexmark-ext-gfm-tasklist:$flexmarkVersion")

    // PDF generation: GDPR (Art. 15) self-service data report
    implementation("com.github.librepdf:openpdf:$openpdfVersion")
    // PDF rendering: first-page thumbnails for PDF attachments
    implementation("org.apache.pdfbox:pdfbox:$pdfboxVersion")
    // Word + Excel generation: the single-issue export (XWPF / XSSF)
    implementation("org.apache.poi:poi-ooxml:$poiVersion")

    // External calendars (ics package): the recurrence engine that expands the
    // RRULEs the package has checked. Groovy, jparsec and Caffeine are optional
    // feature variants in ical4j's Gradle metadata and are not pulled in.
    implementation("org.mnode.ical4j:ical4j:$ical4jVersion")
    // Statutory holidays by region, computed for any year without a network.
    implementation("de.focus-shift:jollyday-core:$jollydayVersion")
    implementation("de.focus-shift:jollyday-jackson:$jollydayVersion")
    // The HTTP client for requests to addresses somebody else chose: the calendar
    // fetcher and the logo fetcher, both through common/PublicDns. MinIO brings it
    // anyway; it is declared here because they depend on it directly: its Dns hook
    // lets a request connect to exactly the address that was checked, which the
    // JDK client cannot do.
    implementation("com.squareup.okhttp3:okhttp:$okhttpVersion")
    implementation("com.google.guava:guava:$guavaVersion")

    // Security & SSO
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-security-oauth2-client")
    implementation("org.springframework.boot:spring-boot-starter-security-oauth2-resource-server")
    implementation("org.springframework.boot:spring-boot-starter-security-saml2")
    implementation("org.springframework.boot:spring-boot-starter-ldap")
    implementation("org.springframework.security:spring-security-ldap")

    // Rate limiting
    implementation("com.bucket4j:bucket4j-core:$bucket4jVersion")

    // Object storage: S3 protocol (MinIO, AWS S3, GCS interop, R2, Spaces, …)
    implementation("io.minio:minio:$minioVersion")
    // Object storage: Azure Blob Storage (native API — Azure does not speak S3)
    implementation("com.azure:azure-storage-blob:$azureStorageBlobVersion")

    // API documentation: OpenAPI 3.1 spec + Scalar UI
    implementation("org.springdoc:springdoc-openapi-starter-webmvc-scalar:$springdocScalarVersion")

    // MCP (Model Context Protocol) server — synchronous WebMVC Streamable-HTTP
    // transport. Auto-configures a RouterFunction served by the existing
    // DispatcherServlet under /mcp, so requests pass through the Spring Security
    // filter chain like any other endpoint. Version comes from the Spring AI BOM.
    implementation("org.springframework.ai:spring-ai-starter-mcp-server-webmvc")

    // Lombok (compile-time only — excluded from the runtime/boot jar automatically)
    compileOnly("org.projectlombok:lombok")
    annotationProcessor("org.projectlombok:lombok")

    // Tests
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.boot:spring-boot-starter-data-mongodb-test")
    testImplementation("org.springframework.boot:spring-boot-starter-security-test")
    testImplementation("org.springframework.boot:spring-boot-starter-validation-test")
    testImplementation("org.springframework.boot:spring-boot-starter-mail-test")
    // Real-infrastructure integration tests: a throwaway MongoDB container wired
    // in via @ServiceConnection (skipped automatically when Docker is unavailable).
    // Spring Boot manages Testcontainers through a nested BOM import that Gradle's
    // platform does not propagate to individual modules, so import it explicitly
    // at the exact version Spring Boot 4.2.0 pins (testcontainers.version=2.0.5).
    testImplementation(platform("org.testcontainers:testcontainers-bom:2.0.5"))
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-mongodb")
    // Module encapsulation: see timetracking/ModuleBoundaryTest.
    testImplementation("com.tngtech.archunit:archunit-junit5:$archunitVersion")
    // The tests of both fetchers: a local server, for the calendar fetcher over
    // HTTPS with a throwaway certificate authority, in the same version as the
    // client they talk to.
    testImplementation("com.squareup.okhttp3:mockwebserver3:$okhttpVersion")
    testImplementation("com.squareup.okhttp3:okhttp-tls:$okhttpVersion")
    // An in-memory directory for the LDAP sign-in tests: a real bind over the
    // wire, the same way the server talks to Active Directory or OpenLDAP.
    // Version managed by Spring Boot.
    testImplementation("com.unboundid:unboundid-ldapsdk")
    testCompileOnly("org.projectlombok:lombok")
    testAnnotationProcessor("org.projectlombok:lombok")

    // --- Forced versions (override the transitive graph exactly like Maven's
    //     <dependencyManagement>). `strictly` is required to force a downgrade. ---
    constraints {
        listOf("bcprov-jdk18on", "bcpkix-jdk18on", "bcutil-jdk18on").forEach { artifact ->
            implementation("org.bouncycastle:$artifact") {
                version { strictly(bouncyCastleVersion) }
                because("BOM pins vulnerable BC 1.78.1 (GHSA-p93r-85wp-75v3, GHSA-c3fc-8qff-9hwx); 1.84 fixes both")
            }
        }
        // MinIO 9 and POI 6 pull commons-codec 1.23.0, whose STRICT Base64 decoding
        // now insists on canonical line separators. OpenSAML/Shibboleth decode IdP
        // certificates strictly, so the usual single-line <ds:X509Certificate> in
        // provider metadata no longer loads and SAML sign-in breaks.
        //
        // Guarded by DynamicRelyingPartyRegistrationRepositoryTest, which loads
        // src/test/resources/saml/idp-metadata.xml: on 1.23.0 all of its tests fail.
        // Remove this constraint once that test passes without it.
        //
        // 1.22.1 is what Spring Boot 4.2.0 manages (commons-codec.version in its BOM).
        // `strictly` also wins over the BOM, so when bumping Boot, compare this with
        // the new BOM: if Boot moves past 1.22.1, rerun the test without the constraint.
        implementation("commons-codec:commons-codec") {
            version { strictly("1.22.1") }
            because("commons-codec 1.23.0 rejects single-line IdP certificates in SAML metadata; "
                + "see DynamicRelyingPartyRegistrationRepositoryTest")
        }
        implementation("org.jsoup:jsoup") {
            version { strictly(jsoupVersion) }
            because("flexmark-html2md-converter drags in an older jsoup; force a current release")
        }
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    // Retain method parameter names — required by Spring MVC / data binding.
    // The Spring Boot plugin adds this too; keep it explicit to be safe.
    options.compilerArgs.add("-parameters")
}

// Replicate Maven's resource filtering of @project.version@ in application*.yml.
// ReplaceTokens uses @token@ delimiters, so Spring's ${...} placeholders are left
// untouched (unlike Gradle's expand(), which would try to evaluate them).
tasks.named<ProcessResources>("processResources") {
    val tokens = mapOf("project.version" to version.toString())
    filesMatching(listOf("application.yml", "application-*.yml")) {
        filter<ReplaceTokens>("tokens" to tokens)
    }
}

// Build only the executable boot jar (no plain -plain.jar), so the Dockerfile
// COPY glob resolves to a single artifact.
tasks.named<Jar>("jar") {
    enabled = false
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // The suite is mostly @SpringBootTest, and Spring's TestContext framework
    // keeps every distinct context alive for the whole run — each one a full
    // application with its own Mongo client, scheduler pool and MCP registry.
    // The default heap ran out partway through once the time-tracking module
    // added three more, and the failure does not name a test: the executor
    // simply dies and the classes after it never run, which reads like a green
    // build with fewer results.
    maxHeapSize = "3g"
    // Two dozen @SpringBootTest classes, each with its own properties block and
    // therefore its own cached context, against a cache that defaults to 32 —
    // so nothing is ever evicted. Capping it below the class count forces LRU
    // eviction, which closes the evicted contexts and releases their Mongo
    // clients and scheduler pools. Each configuration is visited once anyway
    // (the containers are per-class statics), so eviction costs almost nothing
    // and the heap number above stops being load-bearing.
    systemProperty("spring.test.context.cache.maxSize", "8")
    // A cached context outlives its class's MongoDB container, and its scheduler kept running
    // the @Scheduled jobs against the stopped container, and would reach a later class's data if
    // Docker reused the port (HIN-183). No test relies on a job firing by itself; those that test a job
    // call it. See SchedulingConfig.
    systemProperty("hinata.scheduling.enabled", "false")
    // The MCP test client closes every connection after its answer (see
    // McpTestClient#exchange), and the JDK client only sends that header when
    // allowed to.
    systemProperty("jdk.httpclient.allowRestrictedHeaders", "connection")
    // And if it ever does run out, say so. The failure this replaces was an
    // executor that died without naming a test — which reads as a green build
    // with fewer results, and is the same symptom an OOM-killed CI runner
    // produces. A heap problem should name itself.
    jvmArgs("-XX:+ExitOnOutOfMemoryError")
}

// Renders every transactional e-mail (12 templates x de/en x light/dark) into
// build/email-preview/index.html so the designs can be reviewed in a browser
// without a running server or an SMTP round-trip.
//   ./gradlew emailPreview && open hinata-server/build/email-preview/index.html
tasks.register<Test>("emailPreview") {
    group = "documentation"
    description = "Renders all transactional e-mail templates to build/email-preview/."
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    filter { includeTestsMatching("com.ahmadre.hinata.notification.EmailPreviewTest") }
    // The gallery is the whole point of running this, so never skip it as
    // up-to-date or serve it FROM-CACHE after a template edit.
    outputs.upToDateWhen { false }
    testLogging { showStandardStreams = true }
}

// Renders one issue as all four export formats, in German and in English, into
// build/export-preview/ — so "does this document read like something a person
// would want" can be answered by looking at it rather than by a string
// assertion. The unit tests beside it pin the behaviour; this shows the result.
//   ./gradlew exportPreview && open hinata-server/build/export-preview
tasks.register<Test>("exportPreview") {
    group = "documentation"
    description = "Renders a sample issue export (de + en, all formats) to build/export-preview/."
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    filter { includeTestsMatching("com.ahmadre.hinata.issue.export.ExportSampleTest") }
    // The documents are the whole point of running this, so never skip it as
    // up-to-date or serve it FROM-CACHE after a label or a layout changed.
    outputs.upToDateWhen { false }
    testLogging { showStandardStreams = true }
}

// Local debugging: when BOOTRUN_DEBUG_PORT is set, attach a JDWP agent to the
// forked application JVM ONLY (not the Gradle daemon), on that port. Env-gated,
// so CI/normal builds are unaffected. Used by the mono-repo "Full Stack — Local"
// debug tasks — more reliable than `--debug-jvm`, whose fixed default port
// (5005) collides when server + gateway run at once.
System.getenv("BOOTRUN_DEBUG_PORT")?.takeIf { it.isNotBlank() }?.let { port ->
    tasks.named<org.springframework.boot.gradle.tasks.run.BootRun>("bootRun") {
        jvmArgs("-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=*:$port")
    }
}
