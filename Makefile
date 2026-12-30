# Local settings; `make setup` creates .env from .env.example. The example is read first, so that an
# .env written before a setting was added still gets that setting's default.
include .env.example
-include .env
export
# The API runs from here and would inherit these. Docker Compose reads them from .env by itself.
unexport LEDGER_SUPERUSER_PASSWORD KEYCLOAK_ADMIN_PASSWORD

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
.PHONY: help doctor setup build run demo test lint lint-java secrets format down ios-test ios-lint ios-format

help: ## List commands
	@grep -hE '^[a-z-]+:.*## ' Makefile | awk -F':.*## ' '{printf "  make %-10s %s\n", $$1, $$2}'

doctor: ## Check that Java 25 and Docker are ready
	@"$(JAVA_HOME)/bin/java" -version 2>&1 | head -1
	@"$(JAVA_HOME)/bin/java" -version 2>&1 | head -1 | grep -q '"25' || { echo "Java 25 is required; set JAVA_HOME"; exit 1; }
	@docker info --format 'Docker {{.ServerVersion}}' || { echo "Start Docker first"; exit 1; }

.env:
	cp .env.example .env

setup: .env doctor ## Create .env and check tools

build: ## Compile and package, without tests
	$(MVN) package -DskipTests

run: setup ## Start PostgreSQL, Keycloak and the API; Ctrl-C stops the API
	@bash scripts/check-ports.sh
	docker compose up -d --wait
	@bash scripts/check-database-roles.sh
	cd backend && ./mvnw -B -ntp -q package -DskipTests
	@echo
	@echo "Starting the API on http://127.0.0.1:$(LEDGER_API_PORT). It is ready at the line \"Started LedgerApplication\"."
	@echo "  To see it work:  make demo, in a second terminal"
	@echo "  To stop it:      Ctrl-C here. PostgreSQL and Keycloak keep running, and the data stays"
	@echo "  To remove all:   make down, after Ctrl-C"
	@echo
	@"$(JAVA_HOME)/bin/java" -jar backend/target/ledger-backend.jar

# The demo is test code, because it signs in with the same client as the tests. This goal of the
# Spring Boot plugin runs a main class from there. It starts no Spring.
demo: .env ## Play a story against the running API, over HTTP
	@$(MVN) -q spring-boot:test-run -Dspring-boot.run.main-class=com.ledgerwallet.ledger.demo.HttpDemo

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

# --- iOS app (needs a Mac with Xcode 27.3) ---

IOS_DEVICE ?= platform=iOS Simulator,name=iPhone 17
SWIFT_FILES := LedgerWallet LedgerWalletTests LedgerWalletUITests WalletKit/Package.swift WalletKit/Sources WalletKit/Tests

ios-test: ## Test the iOS app in a simulator
	cd ios && xcodebuild test -quiet -project LedgerWallet.xcodeproj -scheme LedgerWallet \
	  -destination '$(IOS_DEVICE)' -derivedDataPath DerivedData

ios-lint: ## Check Swift formatting, and that no amount is a Double
	cd ios && swift format lint --strict --recursive --configuration .swift-format $(SWIFT_FILES)
	bash scripts/check-no-double.sh

ios-format: ## Rewrite Swift files in the project style
	cd ios && swift format --in-place --recursive --configuration .swift-format $(SWIFT_FILES)
