// Inherit from root
plugins {
    `java-library`
}
dependencies {
    api("org.springframework.security:spring-security-oauth2-jose")
    api("org.springframework:spring-web")
    // ErrorResponse.details 를 비었을 때 응답에서 빼는 표시. 사용하는 서비스는 모두 Jackson 을 가지고 있다
    compileOnly("com.fasterxml.jackson.core:jackson-annotations")
    testImplementation("org.springframework.boot:spring-boot-starter-web")
}
tasks.test { useJUnitPlatform() }
