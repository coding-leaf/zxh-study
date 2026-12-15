package com.zxh.architecture;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.library.GeneralCodingRules;
import org.springframework.beans.factory.annotation.Autowired;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noFields;
import static com.tngtech.archunit.library.Architectures.layeredArchitecture;

@AnalyzeClasses(packages = "com.zxh", importOptions = ImportOption.DoNotIncludeTests.class)
class LayerArchitectureTest {

    @ArchTest
    static final ArchRule layeredArchitectureShouldBeEnforced = layeredArchitecture()
            .consideringOnlyDependenciesInLayers()
            .layer("Interfaces").definedBy("com.zxh.interfaces..")
            .layer("Application").definedBy("com.zxh.application..")
            .layer("Domain").definedBy("com.zxh.domain..")
            .layer("Infrastructure").definedBy("com.zxh.infrastructure..")
            .whereLayer("Interfaces").mayNotBeAccessedByAnyLayer()
            .whereLayer("Application").mayOnlyBeAccessedByLayers("Interfaces")
            .whereLayer("Infrastructure").mayNotBeAccessedByAnyLayer()
            .whereLayer("Domain").mayOnlyBeAccessedByLayers("Interfaces", "Application", "Infrastructure");

    @ArchTest
    static final ArchRule domainMustBePureJavaWithZeroFrameworkDependencies = classes()
            .that().resideInAPackage("com.zxh.domain..")
            .should().onlyDependOnClassesThat()
            .resideInAnyPackage("java..", "com.zxh.domain..");

    @ArchTest
    static final ArchRule domainMustNotDependOnSpringMyBatisJdbcRedisHttpOrAi = noClasses()
            .that().resideInAPackage("com.zxh.domain..")
            .should().dependOnClassesThat()
            .resideInAnyPackage(
                    "org.springframework..",
                    "org.apache.ibatis..",
                    "org.mybatis..",
                    "java.sql..",
                    "javax.sql..",
                    "io.lettuce..",
                    "redis.clients..",
                    "jakarta.servlet..",
                    "jakarta.validation..",
                    "com.fasterxml.jackson..",
                    "tools.jackson..",
                    "com.alibaba.cloud.ai..",
                    "org.springframework.ai..",
                    "org.slf4j.."
            );

    @ArchTest
    static final ArchRule noFieldAutowiredAnywhere = noFields()
            .that().areDeclaredInClassesThat().resideInAPackage("com.zxh..")
            .should().beAnnotatedWith(Autowired.class);

    @ArchTest
    static final ArchRule noFieldInjectionAnywhere = GeneralCodingRules.NO_CLASSES_SHOULD_USE_FIELD_INJECTION;

    @ArchTest
    static final ArchRule interfacesMustNeverDependOnInfrastructureOrDataAccess = noClasses()
            .that().resideInAPackage("com.zxh.interfaces..")
            .should().dependOnClassesThat()
            .resideInAnyPackage(
                    "com.zxh.infrastructure..",
                    "org.springframework.jdbc..",
                    "org.springframework.data.redis..",
                    "java.sql..",
                    "javax.sql..",
                    "org.apache.ibatis..",
                    "org.mybatis.."
            );

    @ArchTest
    static final ArchRule agentModuleMustOnlyUseApplicationServicesAndAllowedPortsNeverRepositoriesOrDb = noClasses()
            .that().resideInAPackage("com.zxh.application.agent..")
            .should().dependOnClassesThat()
            .resideInAnyPackage(
                    "com.zxh.infrastructure..",
                    "org.apache.ibatis..",
                    "org.mybatis..",
                    "org.springframework.jdbc..",
                    "org.springframework.data.redis..",
                    "java.sql..",
                    "javax.sql.."
            )
            .orShould().dependOnClassesThat()
            .haveSimpleNameEndingWith("RepositoryPort");
}
