# Local settings; `make setup` creates .env from .env.example.
-include .env
export

# Use a Java 25 JDK even when the default `java` is older. Override with JAVA_HOME=...
BREW_JDK := /opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home
ifneq ($(wildcard $(BREW_JDK)/bin/java),)
JAVA_HOME := $(BREW_JDK)
endif
# Elsewhere (Linux, CI) keep the caller's JAVA_HOME, or derive it from `java` on the PATH.
ifeq ($(strip $(JAVA_HOME)),)
JAVA_HOME := $(shell java -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java\.home = //p')
endif

MVN := cd backend && ./mvnw -B -ntp

.DEFAULT_GOAL := help
.PHONY: help doctor setup build run test lint lint-java secrets format down

help: ## List commands
	@grep -hE '^[a-z-]+:.*## ' Makefile | awk -F':.*## ' '{printf "  make %-9s %s\n", $$1, $$2}'

doctor: ## Check that Java 25 and Docker are ready
	@"$(JAVA_HOME)/bin/java" -version 2>&1 | head -1
	@"$(JAVA_HOME)/bin/java" -version 2>&1 | head -1 | grep -q '"25' || { echo "Java 25 is required; set JAVA_HOME"; exit 1; }
	@docker info --format 'Docker {{.ServerVersion}}' || { echo "Start Docker first"; exit 1; }

.env:
	cp .env.example .env

setup: .env doctor ## Create .env and check tools

build: ## Compile and package, without tests
	$(MVN) package -DskipTests

run: setup ## Start PostgreSQL, migrate, and run the demo
	docker compose up -d --wait postgres
	cd backend && ./mvnw -B -ntp -q package -DskipTests
	@echo
	@"$(JAVA_HOME)/bin/java" -jar backend/target/ledger-backend.jar --spring.profiles.active=demo

test: ## Run all tests, or one class with T=ClassName
ifdef T
	@find backend/src/test -name '$(T).java' | grep -q . || { echo "No test class named $(T)"; exit 1; }
ifneq ($(filter %IT,$(T)),)
	$(MVN) verify -Dit.test='$(T)' -Dtest=SkipUnitTests -Dsurefire.failIfNoSpecifiedTests=false
else
	$(MVN) test -Dtest='$(T)'
endif
else
	$(MVN) verify
endif

lint: lint-java secrets ## Check formatting, Error Prone, and secrets

# `clean` matters: an incremental compile can skip files, and Error Prone only sees what is compiled.
lint-java: ## Check formatting and compile with Error Prone
	$(MVN) spotless:check clean test-compile

secrets: ## Scan Git history and working files for secrets
	bash .github/scripts/secret-scan.sh

format: ## Rewrite Java files in the project style
	$(MVN) spotless:apply

down: .env ## Stop local services and delete their data
	docker compose down --volumes
