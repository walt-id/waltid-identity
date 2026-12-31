# walt.id Identity Docker Environment

This directory contains the Docker Compose configuration that sets up and runs the services and applications of the
walt.id Identity Stack.
You can either run the latest release using pre-built Docker images or build your images locally.

## Prerequisites

Ensure you have the following tools installed:

- [Docker](https://docs.docker.com/engine/install/)
- [Docker Compose](https://docs.docker.com/compose/install/)

---

## Quick Start with Latest Release Images

If you prefer to run the services using latest release pre-built Docker images, follow these steps:

If you have an existing Wallet2 container with the old default SQLite database,
[copy the database](#upgrading-an-existing-wallet2-database) before running `docker compose up` or `docker compose down`.

### Pull the Latest Release Images

Start by pulling the latest release Docker images for the services:

```bash
$ docker compose pull
```

This ensures that you're using the most recent release images from the Docker registry.

### Start the Services

Once the images are pulled, start the services by running:

```bash
$ docker compose up
```

*Note:* If you are facing issues with a new installation, remove the existing containers with `docker compose down` (add `-v` to
also drop the volumes) and run the command above again.

### Upgrading an existing Wallet2 database

Older releases stored the default Wallet2 SQLite database at `/waltid-wallet-api2/wallet2.db`
inside the container. The current Compose file mounts `wallet-api2/data` from the host and uses
`wallet2.db` in that directory. To keep the old database, run these commands from the Compose
directory in Bash before removing or recreating the existing container:

```bash
(
  set -euo pipefail
  copy_failed() {
    printf '%s\n' 'Wallet2 upgrade stopped. Keep the old container and resolve the copy failure before retrying.' >&2
    exit 1
  }
  trap copy_failed ERR
  data=wallet-api2/data
  files=(wallet2.db-wal wallet2.db-shm wallet2.db-journal wallet2.db)

  for file in "${files[@]}"; do
    if [[ -e "$data/$file" || -L "$data/$file" ]]; then
      printf 'Wallet2 upgrade stopped. %s already exists. Keep the old container and resolve the destination before retrying.\n' "$data/$file" >&2
      exit 1
    fi
  done

  docker compose stop wallet-api2
  mkdir -p "$data"
  staging=$(mktemp -d "$data/.wallet2-upgrade.XXXXXX")
  trap 'rm -rf -- "$staging"' EXIT

  docker compose cp wallet-api2:/waltid-wallet-api2/. - |
    tar -tf - | sed 's|^\./||' > "$staging/container-files"
  copied=()
  for file in "${files[@]}"; do
    if grep -Fxq "$file" "$staging/container-files"; then
      docker compose cp "wallet-api2:/waltid-wallet-api2/$file" "$staging/$file"
      [[ -f "$staging/$file" ]] || copy_failed
      copied+=("$file")
    fi
  done
  [[ -s "$staging/wallet2.db" ]] || copy_failed

  for file in "${copied[@]}"; do
    ln "$staging/$file" "$data/$file"
    [[ "$staging/$file" -ef "$data/$file" ]] || copy_failed
  done
  printf 'Copied Wallet2 files to %s:\n' "$data"
  printf '  %s\n' "${copied[@]}"
)
```

Continue only after the copy succeeds and lists `wallet2.db` and every companion file present in the
stopped container (`wallet2.db-wal`, `wallet2.db-shm`, or `wallet2.db-journal`) together in
`wallet-api2/data`. If the copy stops, keep the old container until you have a complete copy.
Start Wallet2 using the updated Compose and configuration files:

```bash
docker compose up -d wallet-api2
```

Startup adds the account tables to the copied database and keeps each wallet linked to its original
account ID. Older releases stored the login details only in memory, so the copied database cannot
restore those logins. Registering the same email creates a new account ID, and the original wallets
stay linked to the original ID. If your deployment already uses a custom persistent database, keep
its configuration and storage mount when upgrading.

### Stop the Services

```bash
$ docker compose down
```

### Tear down the Services

```bash
$ docker compose down -v
```

Wallet2's bind-mounted SQLite data remains in `wallet-api2/data`.

*Note:*
The version of the images pulled is controlled by the `VERSION_TAG` in the `.env` file. By default, it is set to latest,
which pulls the most recent release of the Docker images.
If you prefer to use a specific version, such as a past release, modify the `VERSION_TAG` in the `.env` file before
pulling the images.

## Building and Running Services Locally

### Prerequisites

Ensure you have the following tools installed:

- [Docker](https://docs.docker.com/engine/install/)
- [Docker Compose](https://docs.docker.com/compose/install/)
- [Java 21 SDK](https://adoptium.net/temurin/releases/?version=21)

### Update the VERSION_TAG

Before building locally, ensure the correct version is specified in the `.env` file.
Update the `VERSION_TAG` variable to version `1.0.0-SNAPSHOT`

### Build API Services Docker Images Locally (development)

API Services Docker Images are built with the Ktor Gradle plugin. This
requires Java SDK 21 installed. You build the images by
executing the commands:

```shell
$ cd waltid-identity/
$
$ nano docker-compose/.env # set variable VERSION_TAG=1.0.0-SNAPSHOT so the build version is used
$
$ ./gradlew jibDockerBuild # build docker images
$
$ docker image ls # verify images are built and published in the local docker registry
REPOSITORY             TAG              IMAGE ID       CREATED        SIZE
waltid/issuer-api2     1.0.0-SNAPSHOT   1a4b62c9f0de   55 years ago   361MB
waltid/verifier-api2   1.0.0-SNAPSHOT   9c1de4470bb8   55 years ago   355MB
waltid/wallet-api2     1.0.0-SNAPSHOT   3fa0c7185ed2   55 years ago   578MB

$
```

### Build the Docker Webapp Images Locally

```bash
$ cd docker-compose
$ docker compose build
```

`wallet-demo-compose-web` compiles the Compose Wasm bundle with Gradle inside Docker. The first build is slow.

### Start the Services

```bash
$ docker compose up
```

### Starting services selectively

It is possible to start services selectively, including their dependencies.

#### Start the Compose web wallet and all dependent services

```console
$ docker compose up wallet-demo-compose-web wallet-api2
```

will start automatically:

- caddy
- wallet-api2
- and wallet-demo-compose-web itself

#### Start services using compose profiles

`COMPOSE_PROFILES` environment variable located in the .env file allows the selection of
profiles to start the services for. The services are available with the following profiles:

- **identity** - the current stack implementing the final v1 protocols (issuer-api2, verifier-api2, wallet-api2,
  web-portal2, wallet-demo-compose-web). wallet-api2 has the `auth` feature enabled (email/password JWT; see
  `wallet-api2/config/auth.conf`) and stores accounts and wallets in SQLite under `wallet-api2/data`. The published `stable` tag
  (0.23.0) cannot load that auth config; use `latest`
  or a locally built `1.0.0-SNAPSHOT` image for wallet-api2 when auth is on. The Compose web wallet image is
  built from source (`docker compose build wallet-demo-compose-web`) until a matching tag is published.
- **services** - for API services (issuer-api2, verifier-api2, wallet-api2, vc-repo)
- **apps** - for web applications (web-portal2, wallet-demo-compose-web)
- **valkey** - for the Valkey/Redis service (required when using valkey for session storage)
- **tse** - for the Hashicorp vault service, will be initialized with:
  - a transit secrets engine
  - and authentication methods
    - approle - for my-role, where role-id and secret-id will be output in the console <sup>1</sup>
    - userpass - for myuser with mypassword
    - access-token - with dev-only-token
- **opa** - for the Open Policy Agent service
- **all** - starts all services (equivalent to combining all profiles)

Profiles can be combined, e.g.:

- `COMPOSE_PROFILES=identity,tse` - will start the waltid-identity services and the vault
- `COMPOSE_PROFILES=identity,valkey` - will start the waltid-identity services with valkey for session storage
- `COMPOSE_PROFILES=all` - will start all services including vault, valkey, and opa

<sup>1</sup> - example output:

```console
vault-init            | Role ID: 66f3f095-74c9-b270-9d1f-1f842aa6bf3f
vault-init            | Secret ID: 3abf1e00-2dc1-9e77-0705-9a81a95c7c59
```

### Stop the Services

```bash
$ docker compose down
```

### Tear down the Services

```bash
$ docker compose down -v
```

## Port mapping

### Services

- Issuer API2: [http://localhost:7005](http://localhost:7005)
- Verifier API2: [http://localhost:7004](http://localhost:7004)
- Wallet API2: [http://localhost:7006](http://localhost:7006)

Dependencies

- Valkey (Redis-compatible): `localhost:6379` (requires `--profile valkey` or `--profile all`)
- Hashicorp vault: [http://localhost:8200](http://localhost:8200)
- Open Policy Agent: [http://localhost:8181](http://localhost:8181)

### Apps

- Web Portal2: [http://localhost:7105](http://localhost:7105)
- Compose Web Wallet: [http://localhost:7106](http://localhost:7106)
- Credential Repo: [http://localhost:7103](http://localhost:7103) (included in `services` and `all`). To run it alongside both web apps, set `COMPOSE_PROFILES=identity,services` in `.env` and run `docker compose up`.

Optional `WALLET_BRAND_*` variables in `.env` rewrite that app's `branding.json` (title and Material3 colours) at container start.

## Configurations

Each API service reads the configuration files mounted from its own directory:

- issuer API2: `issuer-api2/config`
- verifier API2: `verifier-api2/config`
- wallet API2: `wallet-api2/config` (including `_features.conf` and `auth.conf` when `auth` is enabled)
- ingress: `Caddyfile`

Issuer API2's `authentication-service.conf` reads the Keycloak client secret
from the environment. Set `KEYCLOAK_CLIENT_SECRET` in the shell or a
secret manager before running `docker compose up`: Compose forwards it to the
container, and the mounted HOCON file resolves it at startup. The tracked
`docker-compose/.env` does not contain this secret; do not add it there. If the
variable is absent, the secret is empty and Keycloak login cannot complete.

## How to

### Select the services to start

- browse `.env` file
- update `COMPOSE_PROFILES` so only the required services are started (see
  [Start services using compose profiles](#start-services-using-compose-profiles))

### Update port number

- browse `.env` file
- update the desired port number

This value will be used by reverse proxy (and services configs, if any).

### Update browser-facing host

- browse `.env` file
- update `PUBLIC_SERVICE_HOST` if browser-facing app URLs should not use `localhost`

This value is used for public frontend configuration such as web-portal2 issuer2, verifier2, and wallet URLs,
and the Compose web wallet's wallet-api2 base URL.

### Select an identity stack version

- browse `.env` file
- update `VERSION_TAG` to a specific image version (e.g. a release version)
  - if not set, `latest` tag is used

## Troubleshooting

### A service or an app is not reachable on its port

Check the status of the containers:

```bash
$ docker compose ps -a
```

- **Some are `Created` instead of `Up`:** one container could not start, and because of that others were not started either.
  A common cause is a port that is already in use: `docker compose up` then stops with an error that contains the port number.
  Stop the program that uses it, or change the port in `.env` (e.g. `PG_ADMIN_PORT` for `8080`, `POSTGRES_DB_PORT` for `5432`),
  and run `docker compose up` again.
- **All containers are `Up`, but a port returns `502`.** The service may still be starting, or its
  [profile](#start-services-using-compose-profiles) may be disabled.
  Caddy also reserves `PG_ADMIN_PORT` (default `8080`), but this stack includes no database admin UI.
  A `502` on that port can persist even with all profiles enabled.

### Updating ports doesn't work

Make sure the ports are also updated in:

- Caddyfile
- issuer-api2/config
  - issuer-service.conf
  - web.conf
- verifier-api2/config
  - verifier-service.conf
  - web.conf
- wallet-api2/config
  - wallet-service.conf
  - web.conf

### Removing the DB volume

```
docker volume rm docker-compose_wallet-api-db
```

### DB Backup / Restore

```
pg_dump -U your_user_name -h your_host -d your_db_name > backup.sql
psql -U your_user_name -h your_host -d your_db_name < backup.sql
```

