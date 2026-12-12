plugins {
    // 로컬에 JDK 25가 없으면 툴체인을 자동으로 내려받는다.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

rootProject.name = "backend-scenario-lab"

// 한 도메인 위에 시나리오를 얹는 모놀리스
include("app")

// 변수 하나만 바꾸는 실험은 lab/ 아래 모듈로 추가한다. 예: include("lab:coupon-race")
