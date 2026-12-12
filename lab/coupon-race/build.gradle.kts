import org.springframework.boot.gradle.plugin.SpringBootPlugin

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
    alias(libs.plugins.spring.boot)
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    implementation(platform(SpringBootPlugin.BOM_COORDINATES))
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    runtimeOnly("org.postgresql:postgresql")

    testImplementation(platform(SpringBootPlugin.BOM_COORDINATES))
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test> {
    useJUnitPlatform()
    // 측정 결과 표를 콘솔에서 바로 보기 위해 표준 출력을 연다.
    testLogging {
        showStandardStreams = true
        events("passed", "skipped", "failed")
    }
    // -Prace.window.ms=0 처럼 넘기면 지연 훅을 조절할 수 있다. (README 참고)
    providers.gradleProperty("race.window.ms").orNull?.let { systemProperty("race.window.ms", it) }
    // 같은 입력이어도 매번 실제로 다시 돌린다.
    outputs.upToDateWhen { false }
}
