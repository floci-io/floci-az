.PHONY: build run run-docker stop stop-docker require-emulator \
        compat-network compat-build compat-run compat-stop compat-python-image compat-java-image compat-dotnet-image compat-node-image compat-cpp-image compat-terraform-image compat-opentofu-image compat-azcli-image \
        run-cosmos-mongo run-cosmos-postgresql run-cosmos-cassandra run-cosmos-gremlin run-cosmos-table run-cosmos-nosql run-sql \
        test test-python-compat test-python-compat-local test-java-compat test-python-strict-compat test-java-published-compat test-java-compat-local test-dotnet-compat test-node-compat test-node-compat-local test-cpp-compat test-servicebus-compat \
        test-blob test-blob-local test-blob-python test-blob-python-local test-blob-java test-blob-java-local test-blob-node test-blob-node-local \
        test-entra-node test-entra-node-local test-teams-node \
        test-search-python test-search-java test-search-node test-search-dotnet \
        test-apim-java \
        test-cosmos test-cosmos-mongo test-cosmos-postgresql test-cosmos-cassandra test-cosmos-gremlin test-cosmos-table test-cosmos-nosql test-cosmos-all \
        test-sql test-mysql test-mariadb test-terraform-compat test-opentofu-compat test-azcli test-azd test-iac-compat compat-docker test-compat clean \
        smoke-native-crypto \
        az-data-sync az-data-check az-data-test arm-data-sync arm-data-check arm-data-test \
        cloud-literals-check cloud-literals-audit cloud-literals-baseline

MVN            = ./mvnw
PYTHON        ?= python3
PORT           = 4577
PID_FILE       = emulator.pid
# How long the quarkus:dev targets wait for /ready before giving up (the first start compiles).
EMULATOR_WAIT_SECONDS ?= 300
# Waits for the quarkus:dev emulator started in the background to answer /ready. Gives up, with the
# tail of emulator.log, when the process exits first or EMULATOR_WAIT_SECONDS pass. /ready, unlike
# /health, answers 200 only once every startup observer has returned and no service reports a problem.
WAIT_FOR_DEV_EMULATOR = waited=0; \
	until curl -sf http://localhost:$(PORT)/ready > /dev/null; do \
		if ! kill -0 $$(cat $(PID_FILE)) 2>/dev/null; then \
			echo "The emulator exited before it was ready. Last lines of emulator.log:" >&2; \
			tail -n 40 emulator.log >&2; exit 1; \
		fi; \
		if [ $$waited -ge $(EMULATOR_WAIT_SECONDS) ]; then \
			echo "The emulator was not ready after $(EMULATOR_WAIT_SECONDS)s. Last lines of emulator.log:" >&2; \
			tail -n 40 emulator.log >&2; exit 1; \
		fi; \
		waited=$$((waited + 1)); sleep 1; \
	done
PYTHON_DIR     = compatibility-tests/sdk-test-python
JAVA_DIR       = compatibility-tests/sdk-test-java
JAVA_REPORTS   = $(CURDIR)/$(JAVA_DIR)/target/surefire-reports
NODE_DIR       = compatibility-tests/sdk-test-node
DOTNET_DIR     = compatibility-tests/sdk-test-dotnet
CPP_DIR        = compatibility-tests/sdk-test-cpp
TERRAFORM_DIR  = compatibility-tests/compat-terraform
OPENTOFU_DIR   = compatibility-tests/compat-opentofu
AZCLI_DIR      = compatibility-tests/compat-azcli
AZD_DIR        = compatibility-tests/compat-azd
COMPAT_NETWORK = compat-net
COMPAT_RESULTS = test-results
FLOCI_AZ_IMAGE = floci-az:test
# Suite image tags carry the repository name: the sibling Floci emulators build suites with the
# same directory names, and on a shared Docker daemon a generic tag lets whichever repo built last
# run its tests against this emulator. CI tags its images the same way (compatibility.yml).
COMPAT_IMAGE_PREFIX = floci-az-
PYTHON_IMAGE   = $(COMPAT_IMAGE_PREFIX)sdk-test-python
JAVA_IMAGE     = $(COMPAT_IMAGE_PREFIX)sdk-test-java
NODE_IMAGE     = $(COMPAT_IMAGE_PREFIX)sdk-test-node
DOTNET_IMAGE   = $(COMPAT_IMAGE_PREFIX)sdk-test-dotnet
CPP_IMAGE      = $(COMPAT_IMAGE_PREFIX)sdk-test-cpp
TERRAFORM_IMAGE = $(COMPAT_IMAGE_PREFIX)compat-terraform
OPENTOFU_IMAGE  = $(COMPAT_IMAGE_PREFIX)compat-opentofu
AZCLI_IMAGE     = $(COMPAT_IMAGE_PREFIX)compat-azcli
AZD_IMAGE       = $(COMPAT_IMAGE_PREFIX)compat-azd

# ── Per-suite container env — single source of truth ─────────────────────────
# Every docker run for a suite (individual test-*-compat targets AND compat-docker)
# must use its SUITE_ENV_* variable; the CI matrix extra_env in
# .github/workflows/compatibility.yml mirrors these (see the sync table in AGENTS.md).
# Suite-internal defaults (FLOCI_AZ_ENDPOINT, EVENTHUB_*, JEST_JUNIT_*) are baked as
# ENV in each suite's Dockerfile — only network-topology overrides belong here.
POD_IDENTITY_ENV = -e AZURE_POD_IDENTITY_AUTHORITY_HOST=http://floci-az:4577
SUITE_ENV_PYTHON = $(POD_IDENTITY_ENV) \
	-e SERVICEBUS_HOST=floci-az-servicebus-default \
	-e SERVICEBUS_AMQP_PORT=5672 \
	-e SERVICEBUS_NAMESPACE=default \
	-e FLOCI_AZ_SERVICES_REDIS_TLS_ENABLED=true \
	-e IOTHUB_MQTT_HOST=floci-az
# The strict storage and Key Vault access tests only (pytest reads PYTEST_ADDOPTS on top of the image's
# entrypoint and splits it like a shell, so the -m expression keeps its inner double quotes).
SUITE_ENV_PYTHON_STRICT = -e 'PYTEST_ADDOPTS=-m "strict_storage_access or strict_keyvault_access"'
SUITE_ENV_JAVA   = $(POD_IDENTITY_ENV) \
	--add-host devstoreaccount1.dfs.core.windows.net:127.0.0.1 \
	-e FLOCI_AZ_ABFS_LOOPBACK=true \
	-e SERVICEBUS_HOST=floci-az-servicebus-default \
	-e SERVICEBUS_AMQPS_PORT=5671 \
	-e SERVICEBUS_NAMESPACE=default
# The messaging tests only (Maven 3.9 appends MAVEN_ARGS to the image's mvn test).
SUITE_ENV_JAVA_PUBLISHED = $(SUITE_ENV_JAVA) \
	-e MAVEN_ARGS=-Dtest=ServiceBusCompatibilityTest,ServiceBusLazyStartTest,ServiceBusRuleCompatibilityTest,ServiceBusSessionExpiryCompatibilityTest,ServiceBusTopicManagementCompatibilityTest,EventHubArmEntitiesTest,EventHubCompatibilityTest,EventHubNamespaceManagementTest,EventHubSdkCompatibilityTest,EventHubStreamCompatibilityTest
SUITE_ENV_NODE   = $(POD_IDENTITY_ENV) \
	-e SERVICEBUS_HOST=floci-az-servicebus-default \
	-e SERVICEBUS_AMQP_PORT=5672 \
	-e SERVICEBUS_NAMESPACE=default
SUITE_ENV_DOTNET = -e SERVICEBUS_HOST=floci-az-servicebus-default \
	-e SERVICEBUS_AMQP_PORT=5672
SERVICEBUS_EMULATOR_ENV = -e FLOCI_AZ_SERVICES_SERVICE_BUS_MOCKED=false
JAVA_SERVICEBUS_EMULATOR_ENV = $(SERVICEBUS_EMULATOR_ENV) \
	-e FLOCI_AZ_SERVICES_SERVICE_BUS_LOCK_DURATION_SECONDS=5
# AksCompatibilityTest drives the mocked AKS control plane; real mode would start a k3s container.
# Container Apps run real revisions, so ContainerAppsKeyVaultSecretCompatibilityTest sees what a replica starts with.
JAVA_EMULATOR_ENV = $(JAVA_SERVICEBUS_EMULATOR_ENV) \
	-e FLOCI_AZ_SERVICES_AKS_MOCKED=true \
	-e FLOCI_AZ_SERVICES_CONTAINER_APPS_MOCKED=false
# The Testcontainers shape: floci-az in a container with the host's Docker socket and published endpoint mode, where
# it must still reach its own brokers over the container network. Only the messaging tests run against it.
JAVA_PUBLISHED_EMULATOR_ENV = $(JAVA_EMULATOR_ENV) \
	-e FLOCI_AZ_DOCKER_ENDPOINT_MODE=published
# azd cannot be pointed at a custom cloud, so its emulator answers for Azure's own hosts. azd down deletes the
# resource group and then purges what Azure soft-deleted with it, so the group delete cascades.
AZD_EMULATOR_ENV = -e FLOCI_AZ_TLS_PUBLIC_HOSTS=true \
	-e FLOCI_AZ_PARITY_OVERRIDES_RESOURCE_GROUP_DELETE=true
# test_redis.py checks the cache's SSL port against floci-az's CA, so the python emulator serves Redis TLS.
REDIS_TLS_EMULATOR_ENV = -e FLOCI_AZ_SERVICES_REDIS_TLS_ENABLED=true
# test_iothub_mqtt.py connects a device with azure-iot-device, which needs the MQTT front door and a broker per hub.
IOTHUB_MQTT_EMULATOR_ENV = -e FLOCI_AZ_SERVICES_IOTHUB_MQTT_ENABLED=true
PYTHON_EMULATOR_ENV = $(SERVICEBUS_EMULATOR_ENV) $(REDIS_TLS_EMULATOR_ENV) $(IOTHUB_MQTT_EMULATOR_ENV)
# The tests marked strict_storage_access and strict_keyvault_access read refusals that only strict access produces.
# They get an emulator of their own: strict on the shared python emulator would refuse the anonymous requests and
# fake tokens other tests send.
PYTHON_STRICT_EMULATOR_ENV = -e FLOCI_AZ_PARITY_OVERRIDES_STRICT_STORAGE_ACCESS=true \
	-e FLOCI_AZ_PARITY_OVERRIDES_STRICT_KEYVAULT_ACCESS=true
# azurerm4-servicebus.bats calls the container web app on its hostname, so the terraform emulator runs App Service sites.
APP_SERVICE_EMULATOR_ENV = -e FLOCI_AZ_SERVICES_APP_SERVICE_MOCKED=false

# PARITY=azure (or strict) starts the emulator of any Docker compat session at that floci-az.parity
# level: `make test-terraform-compat PARITY=azure`. Empty keeps the default level. The nightly parity
# legs in .github/workflows/compatibility.yml set the same variable (emulator axis, see AGENTS.md).
PARITY ?=
PARITY_EMULATOR_ENV = $(if $(PARITY),-e FLOCI_AZ_PARITY=$(PARITY))

# Per-suite build context and image tag, keyed by suite name.
SUITES = python java dotnet node cpp terraform opentofu azcli azd
SUITE_DIR_python    = $(PYTHON_DIR)
SUITE_DIR_java      = $(JAVA_DIR)
SUITE_DIR_node      = $(NODE_DIR)
SUITE_DIR_dotnet    = $(DOTNET_DIR)
SUITE_DIR_cpp       = $(CPP_DIR)
SUITE_DIR_terraform = $(TERRAFORM_DIR)
SUITE_DIR_opentofu  = $(OPENTOFU_DIR)
SUITE_DIR_azcli     = $(AZCLI_DIR)
SUITE_DIR_azd       = $(AZD_DIR)
SUITE_IMAGE_python    = $(PYTHON_IMAGE)
SUITE_IMAGE_java      = $(JAVA_IMAGE)
SUITE_IMAGE_node      = $(NODE_IMAGE)
SUITE_IMAGE_dotnet    = $(DOTNET_IMAGE)
SUITE_IMAGE_cpp       = $(CPP_IMAGE)
SUITE_IMAGE_terraform = $(TERRAFORM_IMAGE)
SUITE_IMAGE_opentofu  = $(OPENTOFU_IMAGE)
SUITE_IMAGE_azcli     = $(AZCLI_IMAGE)
SUITE_IMAGE_azd       = $(AZD_IMAGE)

# ── Canned recipes for Docker compat sessions ─────────────────────────────────
# One docker run for a suite container against the running emulator, then the same
# zero-tests check CI runs: a suite that exits 0 without executing a test fails here.
# The marker keeps a stale report in a reused results directory from counting.
# $(call RUN_SUITE,<suite>,<results-subdir>,<env args>,<late args e.g. --entrypoint>,<container cmd>)
COMPAT_TEST_COUNT_CHECK = python3 $(CURDIR)/.github/ci/compat-test-count-check.py
define RUN_SUITE
mkdir -p "$(CURDIR)/$(COMPAT_RESULTS)/$(2)" && \
touch "$(CURDIR)/$(COMPAT_RESULTS)/$(2)/.run-started" && \
docker run --rm --network $(COMPAT_NETWORK) \
	-e FLOCI_AZ_ENDPOINT=http://floci-az:4577 \
	$(3) \
	-v "$(CURDIR)/$(COMPAT_RESULTS)/$(2):/results" \
	$(4) \
	$(SUITE_IMAGE_$(1)) $(5) && \
$(COMPAT_TEST_COUNT_CHECK) --newer-than "$(CURDIR)/$(COMPAT_RESULTS)/$(2)/.run-started" "$(CURDIR)/$(COMPAT_RESULTS)/$(2)"
endef

# Full session: build + start emulator, build suite image, run suite, always stop.
# $(call COMPAT_SESSION,<suite>,<results-subdir>,<suite env>,<late args>,<container cmd>,<emulator env>)
define COMPAT_SESSION
@mkdir -p $(COMPAT_RESULTS)/$(2)
$(MAKE) compat-build
$(MAKE) compat-run FLOCI_AZ_COMPAT_EXTRA_ENV="$(6)"
@EXIT=0; \
$(MAKE) compat-$(1)-image || EXIT=$$?; \
if [ $$EXIT -eq 0 ]; then \
	$(call RUN_SUITE,$(1),$(2),$(3),$(4),$(5)); \
	EXIT=$$?; \
fi; \
$(MAKE) -C $(CURDIR) compat-stop; exit $$EXIT
endef

# ── Build ─────────────────────────────────────────────────────────────────────

build:
	$(MVN) compile

# ── Emulator: local start / stop ──────────────────────────────────────────────

run:
	$(MVN) quarkus:dev -Dno-color \
		"-Dfloci-az.tls.enabled=true" \
		> emulator.log 2>&1 & echo $$! > $(PID_FILE)
	@echo "Waiting for emulator to start on port $(PORT)..."
	@$(WAIT_FOR_DEV_EMULATOR)
	@echo "Emulator is up!"

run-docker:
	docker compose up -d --build floci-az
	@echo "Waiting for Docker emulator to start on port $(PORT)..."
	@until curl -s http://127.0.0.1:$(PORT)/health > /dev/null; do sleep 1; done
	@echo "Docker emulator is up!"

stop:
	@if [ -f $(PID_FILE) ]; then \
		kill $$(cat $(PID_FILE)) 2>/dev/null || true; \
		rm $(PID_FILE); \
	fi
	@kill $$(lsof -ti :$(PORT) -P 2>/dev/null) 2>/dev/null || true
	@until ! lsof -ti :$(PORT) -P > /dev/null 2>&1; do sleep 1; done
	@echo "Emulator stopped."

stop-docker:
	docker compose down

require-emulator:
	@curl -s http://127.0.0.1:$(PORT)/health > /dev/null || \
		(echo "floci-az emulator is not reachable at http://127.0.0.1:$(PORT). Run 'make run' first, or use a Docker target such as 'make test-blob'."; exit 1)

# ── Compatibility environment — mirrors .github/workflows/compatibility.yml ──

compat-network:
	@docker network inspect $(COMPAT_NETWORK) >/dev/null 2>&1 || docker network create $(COMPAT_NETWORK)

# JVM image for the local dev loop; CI builds the native image via docker/Dockerfile.native-package.
compat-build:
	$(MVN) clean package -DskipTests -q
	docker build -f docker/Dockerfile.jvm-package -t $(FLOCI_AZ_IMAGE) .

compat-run: compat-network
	@docker rm -f floci-az >/dev/null 2>&1 || true
	docker run -d --name floci-az --network $(COMPAT_NETWORK) \
		-v /var/run/docker.sock:/var/run/docker.sock \
		-p $(PORT):4577 \
		-e FLOCI_AZ_DOCKER_NETWORK=$(COMPAT_NETWORK) \
		-e FLOCI_AZ_TLS_ENABLED=true \
		-e FLOCI_AZ_HOSTNAME=floci-az \
		$(FLOCI_AZ_COMPAT_EXTRA_ENV) \
		$(PARITY_EMULATOR_ENV) \
		$(FLOCI_AZ_IMAGE)
	@echo "Waiting for floci-az Docker emulator to start on port $(PORT)..."
	@until curl -sf http://127.0.0.1:$(PORT)/health > /dev/null; do sleep 1; done
	@echo "floci-az Docker emulator is up!"

# Stops the emulator gracefully first so its own shutdown hooks clean up what they can, then
# reaps every sidecar it spawned: anything on the compat network carrying the label the
# emulator stamps on each container it creates (floci_emulator=floci-az). Both filters must
# match, so a floci-az started outside this session or an unrelated container is never touched.
compat-stop:
	@docker stop -t 30 floci-az >/dev/null 2>&1 || true
	@SIDECARS=$$(docker ps -aq --filter "network=$(COMPAT_NETWORK)" --filter "label=floci_emulator=floci-az"); \
	if [ -n "$$SIDECARS" ]; then docker rm -f -v $$SIDECARS >/dev/null 2>&1 || true; fi
	@docker rm -f floci-az >/dev/null 2>&1 || true
	@docker network rm $(COMPAT_NETWORK) >/dev/null 2>&1 || true

define IMAGE_RULE
compat-$(1)-image:
	docker build -t $$(SUITE_IMAGE_$(1)) -f $$(SUITE_DIR_$(1))/Dockerfile $$(SUITE_DIR_$(1))/
endef
$(foreach s,$(SUITES),$(eval $(call IMAGE_RULE,$(s))))

# ── Emulator: start with a specific Cosmos engine enabled ─────────────────────

COSMOS_ENGINES = mongo postgresql cassandra gremlin table nosql
COSMOS_PROP_mongo = mongodb
COSMOS_RUNLABEL_mongo = MongoDB
COSMOS_RUNLABEL_postgresql = PostgreSQL
COSMOS_RUNLABEL_cassandra = Cassandra
COSMOS_RUNLABEL_gremlin = Gremlin
COSMOS_RUNLABEL_table = Table
COSMOS_RUNLABEL_nosql = NoSQL
COSMOS_TEST_mongo = CosmosMongoEngineCompatibilityTest
COSMOS_TEST_postgresql = CosmosPostgresEngineCompatibilityTest
COSMOS_TEST_cassandra = CosmosCassandraEngineCompatibilityTest
COSMOS_TEST_gremlin = CosmosGremlinEngineCompatibilityTest
COSMOS_TEST_table = CosmosTableEngineCompatibilityTest
COSMOS_TEST_nosql = CosmosNoSqlEngineCompatibilityTest
COSMOS_TESTHDR_mongo = MongoDB engine test
COSMOS_TESTHDR_postgresql = PostgreSQL engine test
COSMOS_TESTHDR_cassandra = Cassandra engine test (ScyllaDB may take ~60s to boot)
COSMOS_TESTHDR_gremlin = Gremlin engine test
COSMOS_TESTHDR_table = Table engine test
COSMOS_TESTHDR_nosql = NoSQL engine test (embedded)

# run-cosmos-<engine> starts quarkus:dev with that engine enabled and TLS on, as `run` does: the
# NoSQL engine test builds the Java Cosmos client, which only speaks HTTPS, and the protocol-sniffing
# proxy keeps plain HTTP working for the other engines.
# test-cosmos-<engine> runs its Java suite against it, always stops (also when the start fails or
# times out), and fails when the class ran no
# test (an engine that never came up makes the class skip itself, which Maven reports as a pass).
define COSMOS_RULES
run-cosmos-$(1):
	$$(MVN) quarkus:dev -Dno-color "-Dfloci-az.tls.enabled=true" "-Dfloci-az.services.cosmos.engines.$$(or $$(COSMOS_PROP_$(1)),$(1)).enabled=true" > emulator.log 2>&1 & echo $$$$! > $$(PID_FILE)
	@$$(WAIT_FOR_DEV_EMULATOR)
	@echo "Emulator is up! ($$(COSMOS_RUNLABEL_$(1)) engine enabled)"

test-cosmos-$(1):
	@echo "==> Cosmos $$(COSMOS_TESTHDR_$(1))"
	@mkdir -p $$(JAVA_REPORTS)
	$$(MAKE) run-cosmos-$(1) && touch $$(JAVA_REPORTS)/.run-started && \
	cd $$(JAVA_DIR) && mvn test -Dtest=$$(COSMOS_TEST_$(1)) && \
	$$(COMPAT_TEST_COUNT_CHECK) --newer-than "$$(JAVA_REPORTS)/.run-started" "$$(JAVA_REPORTS)"; \
	EXIT=$$$$?; $$(MAKE) -C $$(CURDIR) stop; exit $$$$EXIT
endef
$(foreach e,$(COSMOS_ENGINES),$(eval $(call COSMOS_RULES,$(e))))

run-sql:
	$(MVN) quarkus:dev -Dno-color \
		"-Dfloci-az.services.sql.data-plane.provider=managed" \
		"-Dfloci-az.services.sql.accept-eula=Y" > emulator.log 2>&1 & echo $$! > $(PID_FILE)
	@$(WAIT_FOR_DEV_EMULATOR)
	@echo "Emulator is up! (SQL service — EULA accepted)"

# ── SDK compatibility tests — Docker by default ───────────────────────────────

test-python-compat:
	@echo "==> Python SDK compatibility tests (Docker)"
	$(call COMPAT_SESSION,python,python,$(SUITE_ENV_PYTHON),,,$(PYTHON_EMULATOR_ENV))

test-python-strict-compat:
	@echo "==> Python SDK strict storage and Key Vault access tests (Docker)"
	$(call COMPAT_SESSION,python,python-strict,$(SUITE_ENV_PYTHON_STRICT),,,$(PYTHON_STRICT_EMULATOR_ENV))

test-java-compat:
	@echo "==> Java SDK compatibility tests (Docker)"
	$(call COMPAT_SESSION,java,java,$(SUITE_ENV_JAVA) -v /var/run/docker.sock:/var/run/docker.sock,,,$(JAVA_EMULATOR_ENV))

test-java-published-compat:
	@echo "==> Java SDK messaging compatibility tests, emulator in published endpoint mode (Docker)"
	$(call COMPAT_SESSION,java,java-published,$(SUITE_ENV_JAVA_PUBLISHED) -v /var/run/docker.sock:/var/run/docker.sock,,,$(JAVA_PUBLISHED_EMULATOR_ENV))

test-node-compat:
	@echo "==> Node.js SDK compatibility tests (Docker)"
	$(call COMPAT_SESSION,node,node,$(SUITE_ENV_NODE),,,$(SERVICEBUS_EMULATOR_ENV))

test-teams-node: compat-build compat-node-image
	@mkdir -p "$(CURDIR)/$(COMPAT_RESULTS)/teams-node"
	@touch "$(CURDIR)/$(COMPAT_RESULTS)/teams-node/.run-started"
	FLOCI_AZ_PARITY="$(PARITY)" bash .github/ci/teams-compat.sh "$(FLOCI_AZ_IMAGE)" "$(NODE_IMAGE)" "$(CURDIR)/$(COMPAT_RESULTS)/teams-node" jvm
	$(COMPAT_TEST_COUNT_CHECK) --min 1 --newer-than "$(CURDIR)/$(COMPAT_RESULTS)/teams-node/.run-started" "$(CURDIR)/$(COMPAT_RESULTS)/teams-node"

test-dotnet-compat:
	@echo "==> .NET Service Bus SDK compatibility tests (Docker)"
	$(call COMPAT_SESSION,dotnet,dotnet,$(SUITE_ENV_DOTNET),,,$(SERVICEBUS_EMULATOR_ENV))

# No -local variant: the toolchain lives in the image, so this suite is Docker-only.
test-cpp-compat:
	@echo "==> C++ SDK compatibility tests (Docker)"
	$(call COMPAT_SESSION,cpp,cpp,,,)

test-python-compat-local:
	@echo "==> Python SDK compatibility tests (all services, local emulator)"
	@cd $(PYTHON_DIR) && \
	if [ ! -d venv ]; then python3 -m venv venv; fi && \
	./venv/bin/pip install -q -r requirements.txt && \
	./venv/bin/pytest tests/ -v

test-java-compat-local:
	@echo "==> Java SDK compatibility tests (local emulator)"
	cd $(JAVA_DIR) && mvn test -q

test-node-compat-local:
	@echo "==> Node.js SDK compatibility tests (local emulator)"
	@cd $(NODE_DIR) && \
	npm install --silent && \
	npm test

test-servicebus-compat:
	@echo "==> Service Bus Java SDK compatibility tests"
	cd $(JAVA_DIR) && mvn test -Dtest=ServiceBusCompatibilityTest -q

# ── Blob compatibility subset ─────────────────────────────────────────────────

test-blob-python:
	@echo "==> Blob Storage Python SDK compatibility tests (Docker)"
	$(call COMPAT_SESSION,python,blob-python,,--entrypoint pytest,tests/test_blob.py -q --junit-xml=/results/junit.xml)

test-blob-java:
	@echo "==> Blob Storage Java SDK compatibility tests (Docker)"
	$(call COMPAT_SESSION,java,blob-java,,--entrypoint bash,-c 'mvn test -Dtest=BlobCompatibilityTest; status=$$?; cp target/surefire-reports/TEST-*.xml /results/ 2>/dev/null || true; exit $$status')

test-blob-node:
	@echo "==> Blob Storage Node.js SDK compatibility tests (Docker)"
	$(call COMPAT_SESSION,node,blob-node,$(SUITE_ENV_NODE) -e JEST_JUNIT_OUTPUT_DIR=/results -e JEST_JUNIT_OUTPUT_NAME=junit.xml,--entrypoint npm,test -- --runTestsByPath tests/blob.test.ts)

test-entra-node:
	@echo "==> Entra ID / Graph Node.js SDK compatibility tests (Docker)"
	$(call COMPAT_SESSION,node,entra-node,$(SUITE_ENV_NODE) -e JEST_JUNIT_OUTPUT_DIR=/results -e JEST_JUNIT_OUTPUT_NAME=junit.xml,--entrypoint npm,test -- --runTestsByPath tests/entra.test.ts)

test-apim-java:
	@echo "==> API Management Java compatibility tests (Docker)"
	$(call COMPAT_SESSION,java,apim-java,,--entrypoint bash,-c 'mvn test -Dtest=ApiManagementCompatibilityTest; status=$$?; cp target/surefire-reports/TEST-*.xml /results/ 2>/dev/null || true; exit $$status')

# ── AI Search compatibility subset ────────────────────────────────────────────
# Each suite starts the Solr sidecar through the emulator's Docker socket on its first query.

test-search-python:
	@echo "==> AI Search Python SDK compatibility tests (Docker)"
	$(call COMPAT_SESSION,python,search-python,,--entrypoint pytest,tests/test_search.py -q --junit-xml=/results/junit.xml)

test-search-java:
	@echo "==> AI Search Java SDK compatibility tests (Docker)"
	$(call COMPAT_SESSION,java,search-java,$(SUITE_ENV_JAVA),--entrypoint bash,-c 'mvn test -Dtest=SearchCompatibilityTest; status=$$?; cp target/surefire-reports/TEST-*.xml /results/ 2>/dev/null || true; exit $$status',$(JAVA_EMULATOR_ENV))

test-search-node:
	@echo "==> AI Search Node.js SDK compatibility tests (Docker)"
	$(call COMPAT_SESSION,node,search-node,$(SUITE_ENV_NODE) -e JEST_JUNIT_OUTPUT_DIR=/results -e JEST_JUNIT_OUTPUT_NAME=junit.xml,--entrypoint npm,test -- --runTestsByPath tests/search.test.ts)

test-search-dotnet:
	@echo "==> AI Search .NET SDK compatibility tests (Docker)"
	$(call COMPAT_SESSION,dotnet,search-dotnet,$(SUITE_ENV_DOTNET),,--treenode-filter '/*/*/SearchCompatibilityTests/*',$(SERVICEBUS_EMULATOR_ENV))

test-blob:
	@echo "==> Blob Storage SDK compatibility tests (Docker)"
	@mkdir -p $(COMPAT_RESULTS)/blob-python $(COMPAT_RESULTS)/blob-node $(COMPAT_RESULTS)/blob-java
	$(MAKE) compat-build
	$(MAKE) compat-run
	@EXIT=0; \
	$(MAKE) compat-python-image || EXIT=$$?; \
	if [ $$EXIT -eq 0 ]; then $(MAKE) compat-node-image || EXIT=$$?; fi; \
	if [ $$EXIT -eq 0 ]; then $(MAKE) compat-java-image || EXIT=$$?; fi; \
	if [ $$EXIT -eq 0 ]; then \
		$(call RUN_SUITE,python,blob-python,,--entrypoint pytest,tests/test_blob.py -q --junit-xml=/results/junit.xml); \
		EXIT=$$?; \
	fi; \
	if [ $$EXIT -eq 0 ]; then \
		$(call RUN_SUITE,node,blob-node,$(SUITE_ENV_NODE) -e JEST_JUNIT_OUTPUT_DIR=/results -e JEST_JUNIT_OUTPUT_NAME=junit.xml,--entrypoint npm,test -- --runTestsByPath tests/blob.test.ts); \
		EXIT=$$?; \
	fi; \
	if [ $$EXIT -eq 0 ]; then \
		$(call RUN_SUITE,java,blob-java,,--entrypoint bash,-c 'mvn test -Dtest=BlobCompatibilityTest; status=$$?; cp target/surefire-reports/TEST-*.xml /results/ 2>/dev/null || true; exit $$status'); \
		EXIT=$$?; \
	fi; \
	$(MAKE) -C $(CURDIR) compat-stop; exit $$EXIT

test-blob-python-local: require-emulator
	@echo "==> Blob Storage Python SDK compatibility tests (local emulator)"
	@cd $(PYTHON_DIR) && \
	if [ ! -d venv ]; then python3 -m venv venv; fi && \
	./venv/bin/pip install -q -r requirements.txt && \
	FLOCI_AZ_ENDPOINT=http://127.0.0.1:$(PORT) ./venv/bin/pytest -q tests/test_blob.py

test-blob-java-local: require-emulator
	@echo "==> Blob Storage Java SDK compatibility tests (local emulator)"
	cd $(JAVA_DIR) && FLOCI_AZ_ENDPOINT=http://127.0.0.1:$(PORT) mvn test -Dtest=BlobCompatibilityTest

test-blob-node-local: require-emulator
	@echo "==> Blob Storage Node.js SDK compatibility tests (local emulator)"
	@cd $(NODE_DIR) && \
	npm install --silent && \
	FLOCI_AZ_ENDPOINT=http://127.0.0.1:$(PORT) npm test -- --runTestsByPath tests/blob.test.ts

test-entra-node-local: require-emulator
	@echo "==> Entra ID / Graph Node.js SDK compatibility tests (local emulator)"
	@cd $(NODE_DIR) && \
	npm install --silent && \
	FLOCI_AZ_ENDPOINT=http://127.0.0.1:$(PORT) npm test -- --runTestsByPath tests/entra.test.ts

test-blob-local:
	@echo "==> Blob Storage SDK compatibility tests (local emulator)"
	$(MAKE) run
	$(MAKE) test-blob-python-local; \
	EXIT=$$?; if [ $$EXIT -eq 0 ]; then $(MAKE) test-blob-node-local; EXIT=$$?; fi; \
	if [ $$EXIT -eq 0 ]; then $(MAKE) test-blob-java-local; EXIT=$$?; fi; \
	$(MAKE) -C $(CURDIR) stop; exit $$EXIT

# ── Cosmos / SQL compatibility ────────────────────────────────────────────────

test-cosmos:
	@echo "==> Cosmos DB NoSQL (in-memory) compatibility tests"
	@cd $(PYTHON_DIR) && \
	if [ ! -d venv ]; then python3 -m venv venv; fi && \
	./venv/bin/pip install -q -r requirements.txt && \
	./venv/bin/pytest tests/test_cosmos.py -v
	@echo "==> Cosmos DB NoSQL (in-memory) compatibility tests (Java)"
	@cd $(JAVA_DIR) && mvn test -Dtest=CosmosCompatibilityTest -q
	@echo "==> Cosmos DB NoSQL (in-memory) compatibility tests (Node)"
	@cd $(NODE_DIR) && \
	npm install --silent && \
	npx jest cosmos.test --testTimeout=30000

test-cosmos-all:
	@echo "==> All Cosmos engine tests (runs one by one, requires Docker)"
	@failed=""; \
	for e in $(COSMOS_ENGINES); do \
		$(MAKE) test-cosmos-$$e || failed="$$failed $$e"; \
	done; \
	if [ -n "$$failed" ]; then echo "Cosmos engine suites failed:$$failed"; exit 1; fi; \
	echo "All Cosmos engine suites passed."

test-sql:
	@echo "==> Azure SQL Database compatibility test (requires Docker)"
	@mkdir -p $(JAVA_REPORTS)
	$(MAKE) run-sql && touch $(JAVA_REPORTS)/.run-started && \
	cd $(JAVA_DIR) && mvn test -Dtest=SqlCompatibilityTest && \
	$(COMPAT_TEST_COUNT_CHECK) --newer-than "$(JAVA_REPORTS)/.run-started" "$(JAVA_REPORTS)"; \
	EXIT=$$?; $(MAKE) -C $(CURDIR) stop; exit $$EXIT

test-mysql:
	@echo "==> Azure Database for MySQL compatibility test (requires Docker)"
	$(MAKE) run
	cd $(JAVA_DIR) && mvn test -Dtest=MySqlCompatibilityTest; \
	EXIT=$$?; $(MAKE) -C $(CURDIR) stop; exit $$EXIT

test-mariadb:
	@echo "==> Azure Database for MariaDB compatibility test (requires Docker)"
	$(MAKE) run
	cd $(JAVA_DIR) && mvn test -Dtest=MariaDbCompatibilityTest; \
	EXIT=$$?; $(MAKE) -C $(CURDIR) stop; exit $$EXIT

test-eventgrid:
	@echo "==> Azure Event Grid compatibility test (Java SDK, no Docker)"
	$(MAKE) run
	cd $(JAVA_DIR) && mvn test -Dtest=EventGridCompatibilityTest; \
	EXIT=$$?; $(MAKE) -C $(CURDIR) stop; exit $$EXIT

# ── IaC compatibility ─────────────────────────────────────────────────────────

test-terraform-compat:
	@echo "==> Terraform IaC compatibility tests (Docker)"
	$(call COMPAT_SESSION,terraform,terraform,,,,$(APP_SERVICE_EMULATOR_ENV))

test-opentofu-compat:
	@echo "==> OpenTofu IaC compatibility tests (Docker)"
	$(call COMPAT_SESSION,opentofu,opentofu,,,)

test-iac-compat:
	$(MAKE) test-terraform-compat
	$(MAKE) test-opentofu-compat

test-azcli:
	@echo "==> Azure CLI compatibility tests (Docker)"
	$(call COMPAT_SESSION,azcli,azcli,,,)

test-azd:
	@echo "==> azd compatibility tests (Docker)"
	$(call COMPAT_SESSION,azd,azd,,,,$(AZD_EMULATOR_ENV))

# ── Full compatibility suite ──────────────────────────────────────────────────

compat-docker:
	$(MAKE) compat-build
	$(MAKE) compat-run FLOCI_AZ_COMPAT_EXTRA_ENV="$(JAVA_EMULATOR_ENV) $(AZD_EMULATOR_ENV) $(REDIS_TLS_EMULATOR_ENV) $(IOTHUB_MQTT_EMULATOR_ENV) $(APP_SERVICE_EMULATOR_ENV)"
	@mkdir -p $(COMPAT_RESULTS)/azd $(COMPAT_RESULTS)/python $(COMPAT_RESULTS)/node $(COMPAT_RESULTS)/java $(COMPAT_RESULTS)/dotnet $(COMPAT_RESULTS)/cpp $(COMPAT_RESULTS)/terraform $(COMPAT_RESULTS)/opentofu $(COMPAT_RESULTS)/azcli
	@EXIT=0; \
	$(MAKE) compat-python-image || EXIT=$$?; \
	if [ $$EXIT -eq 0 ]; then $(MAKE) compat-node-image || EXIT=$$?; fi; \
	if [ $$EXIT -eq 0 ]; then $(MAKE) compat-java-image || EXIT=$$?; fi; \
	if [ $$EXIT -eq 0 ]; then $(MAKE) compat-dotnet-image || EXIT=$$?; fi; \
	if [ $$EXIT -eq 0 ]; then $(MAKE) compat-cpp-image || EXIT=$$?; fi; \
	if [ $$EXIT -eq 0 ]; then $(MAKE) compat-terraform-image || EXIT=$$?; fi; \
	if [ $$EXIT -eq 0 ]; then $(MAKE) compat-opentofu-image || EXIT=$$?; fi; \
	if [ $$EXIT -eq 0 ]; then $(MAKE) compat-azcli-image || EXIT=$$?; fi; \
	if [ $$EXIT -eq 0 ]; then $(MAKE) compat-azd-image || EXIT=$$?; fi; \
	if [ $$EXIT -eq 0 ]; then \
		echo "==> Python SDK tests"; \
		$(call RUN_SUITE,python,python,$(SUITE_ENV_PYTHON),,); \
		EXIT=$$?; \
	fi; \
	if [ $$EXIT -eq 0 ]; then \
		echo "==> Node.js SDK tests"; \
		$(call RUN_SUITE,node,node,$(SUITE_ENV_NODE),,); \
		EXIT=$$?; \
	fi; \
	if [ $$EXIT -eq 0 ]; then \
		echo "==> Java SDK tests"; \
		$(call RUN_SUITE,java,java,$(SUITE_ENV_JAVA) -v /var/run/docker.sock:/var/run/docker.sock,,); \
		EXIT=$$?; \
	fi; \
	if [ $$EXIT -eq 0 ]; then \
		echo "==> .NET SDK tests"; \
		$(call RUN_SUITE,dotnet,dotnet,$(SUITE_ENV_DOTNET),,); \
		EXIT=$$?; \
	fi; \
	if [ $$EXIT -eq 0 ]; then \
		echo "==> C++ SDK tests"; \
		$(call RUN_SUITE,cpp,cpp,,,); \
		EXIT=$$?; \
	fi; \
	if [ $$EXIT -eq 0 ]; then \
		echo "==> Terraform IaC tests"; \
		$(call RUN_SUITE,terraform,terraform,,,); \
		EXIT=$$?; \
	fi; \
	if [ $$EXIT -eq 0 ]; then \
		echo "==> OpenTofu IaC tests"; \
		$(call RUN_SUITE,opentofu,opentofu,,,); \
		EXIT=$$?; \
	fi; \
	if [ $$EXIT -eq 0 ]; then \
		echo "==> Azure CLI tests"; \
		$(call RUN_SUITE,azcli,azcli,,,); \
		EXIT=$$?; \
	fi; \
	if [ $$EXIT -eq 0 ]; then \
		echo "==> azd tests"; \
		$(call RUN_SUITE,azd,azd,,,); \
		EXIT=$$?; \
	fi; \
	$(MAKE) -C $(CURDIR) compat-stop; exit $$EXIT

test-compat:
	$(MAKE) compat-docker

test: build
	$(MVN) test
	$(MAKE) compat-docker

# ── Native-Image Crypto Smoke Gate ────────────────────────────────────────────

smoke-native-crypto:
	$(MVN) package -Dnative -DskipTests -B -Dquarkus.native.additional-build-args-append="-Ob" -q
	./target/*-runner & echo $$! > /tmp/floci-az-native.pid
	@echo "Waiting for floci-az native runner on port $(PORT)..."
	@EXIT=0; \
	ATTEMPTS=0; \
	until curl -sf http://localhost:$(PORT)/health > /dev/null 2>&1; do \
		ATTEMPTS=$$((ATTEMPTS + 1)); \
		if [ $$ATTEMPTS -ge 120 ]; then \
			echo "floci-az native runner did not become healthy after 120s" >&2; \
			EXIT=1; \
			break; \
		fi; \
		sleep 1; \
	done; \
	if [ $$EXIT -eq 0 ]; then \
		bash scripts/native-crypto-smoke.sh || EXIT=$$?; \
	fi; \
	kill $$(cat /tmp/floci-az-native.pid 2>/dev/null) 2>/dev/null || true; \
	rm -f /tmp/floci-az-native.pid; \
	exit $$EXIT

# ── Vendored Azure cloud data ─────────────────────────────────────────────────
# src/main/resources/azure/clouds.json is generated from the local/azure reference checkouts
# (see tools/cloud/README.md). Without local/ (CI), az-data-check verifies its shape only.

az-data-sync:
	$(PYTHON) tools/cloud/gen_clouds.py

az-data-check:
	@$(PYTHON) tools/cloud/gen_clouds.py --check || { \
		echo ""; \
		echo "error: src/main/resources/azure/clouds.json is out of date or malformed."; \
		echo "       Run 'make az-data-sync' with local/azure checked out and commit the result."; \
		exit 1; \
	}

az-data-test:
	$(PYTHON) -m pytest tools/cloud -q

# src/main/resources/azure/providers.json (the api-versions of every resource type in the served ARM
# namespaces) is generated from local/azure/bicep-types-az (see tools/arm/gen_providers.py). Without
# local/ (CI), arm-data-check verifies its shape only.

arm-data-sync:
	$(PYTHON) tools/arm/gen_providers.py
	$(PYTHON) tools/arm/gen_roles.py

arm-data-check:
	@$(PYTHON) tools/arm/gen_providers.py --check || { \
		echo ""; \
		echo "error: src/main/resources/azure/providers.json is out of date or malformed."; \
		echo "       Run 'make arm-data-sync' with local/azure checked out and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/arm/gen_roles.py --check || { \
		echo ""; \
		echo "error: src/main/resources/azure/role-definitions.json is out of date or malformed."; \
		echo "       Run 'make arm-data-sync' with local/azure checked out and commit the result."; \
		exit 1; \
	}

arm-data-test:
	$(PYTHON) -m pytest tools/arm -q

# Ratchet on hardcoded cloud hosts, the "eastus" default, ARM scope re-parsing in services and the
# per-service global-name guards (see tools/cloud/README.md). az-data-test runs its unit tests.

cloud-literals-check:
	@$(PYTHON) tools/cloud/literals.py --check || { \
		echo ""; \
		echo "error: cloud literals drifted from tools/cloud/literals-baseline.tsv (see above)."; \
		echo "       Fix the new occurrence, or run 'make cloud-literals-baseline' after removing some."; \
		exit 1; \
	}

cloud-literals-baseline:
	$(PYTHON) tools/cloud/literals.py --write-baseline

cloud-literals-audit:
	@$(PYTHON) tools/cloud/literals.py --audit

# ── Cleanup ───────────────────────────────────────────────────────────────────

clean:
	$(MVN) clean
	rm -rf $(PYTHON_DIR)/venv $(PYTHON_DIR)/tests/__pycache__
	rm -rf $(NODE_DIR)/node_modules $(NODE_DIR)/dist
	rm -rf $(COMPAT_RESULTS)
	rm -f emulator.log $(PID_FILE)
