plugins {
    java
    id("org.springframework.boot") version "4.1.3"
    id("io.spring.dependency-management") version "1.1.7"
}

group = "com.cutline"
version = "0.0.1-SNAPSHOT"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    implementation("org.springframework.boot:spring-boot-starter-kafka")
    implementation("org.flywaydb:flyway-mysql")
    // 일별 정산 배치 (3단계 11일차, ADR-020). 실행 기록(BATCH_*)은 MySQL에 두어 실패한 날을 마지막 청크부터 다시 돌린다.
    implementation("org.springframework.boot:spring-boot-starter-batch-jdbc")
    // PG 승인 서킷 브레이커 (ADR-017). 스프링 연동 없이 코어만 쓴다: 설정과 상태 변화 처리를 직접 보이게 두기 위해.
    implementation("io.github.resilience4j:resilience4j-circuitbreaker:2.4.0")
    runtimeOnly("com.mysql:mysql-connector-j")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-mysql")
    testImplementation("org.testcontainers:testcontainers-kafka")
    // 토스 연동 계약 테스트 (3단계 10일차). Jetty를 숨긴 standalone 판을 써서 앱의 웹 서버와 섞이지 않게 한다.
    testImplementation("org.wiremock:wiremock-standalone:3.13.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test> {
    useJUnitPlatform()
}
