package org.example;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;
import org.springframework.data.jpa.repository.JpaRepository;

import static com.tngtech.archunit.base.DescribedPredicate.describe;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

class ArchitectureTest {
    private static final JavaClasses CLASSES = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("org.example");

    @Test void businessLayerDoesNotUseWebFrameworkOrDatabaseLibraries() {
        noClasses().that().resideInAPackage("..service..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "org.springframework.web..", "org.springframework.http..", "jakarta.servlet..",
                        "org.springframework.data..", "org.springframework.jdbc..", "org.springframework.orm..",
                        "jakarta.persistence..", "org.hibernate..", "java.sql..")
                .because("tầng nghiệp vụ không import framework web hay thư viện DB (docs/2026.md)")
                .check(CLASSES);
    }

    @Test void businessLayerDoesNotCallJpaSpecificRepositoryMethods() {
        noClasses().that().resideInAPackage("..service..")
                .should().callMethodWhere(describe("phương thức khai báo trong JpaRepository (flush, saveAndFlush...)",
                        call -> call.getTarget().resolveMember()
                                .map(method -> method.getOwner().isEquivalentTo(JpaRepository.class)).orElse(false)))
                .because("flush/batch là khái niệm của ORM; gói chúng trong repository khi cần")
                .check(CLASSES);
    }

    @Test void controllersGoThroughServices() {
        noClasses().that().resideInAPackage("..controller..")
                .should().dependOnClassesThat().resideInAPackage("..repository..")
                .because("API → Nghiệp vụ → Truy cập dữ liệu; controller không gọi thẳng repository")
                .check(CLASSES);
    }

    @Test void repositoriesDoNotDependOnUpperLayers() {
        noClasses().that().resideInAPackage("..repository..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "..controller..", "..service..", "..config..", "..platform..")
                .because("repository không phụ thuộc ngược vào nghiệp vụ, web hay cấu hình ứng dụng")
                .check(CLASSES);
    }

    @Test void servicesDoNotDependOnOuterLayers() {
        noClasses().that().resideInAPackage("..service..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "..controller..", "..config..", "..platform..")
                .because("service dùng các interface PasswordHasher/TokenIssuer, không dùng adapter cụ thể")
                .check(CLASSES);
    }

    @Test void modelsDoNotDependOnApplicationLayers() {
        noClasses().that().resideInAnyPackage("..entity..", "..dto..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "..controller..", "..service..", "..repository..", "..config..", "..platform..")
                .check(CLASSES);
    }

    @Test void sharedContractsDoNotDependOnApplicationLayers() {
        noClasses().that().resideInAnyPackage("..common..", "..shared..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "..controller..", "..service..", "..repository..", "..config..", "..platform..", "..dto..", "..entity..")
                .because("lỗi và hợp đồng dùng chung không kéo theo các tầng sử dụng chúng")
                .check(CLASSES);
    }

    @Test void layerPackagesAreFreeOfCycles() {
        slices().matching("org.example.(*)..")
                .should().beFreeOfCycles()
                .because("các package theo tầng phải tạo đồ thị phụ thuộc không có chu trình")
                .check(CLASSES);
    }
}
