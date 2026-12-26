# Running the taxi Traccar in Docker

This folder builds one image, `traccar-taxi:<tag>`, that holds the server from this
repository and the web app from [traccar-web](https://github.com/marouaneunix/traccar-web),
laid out like a normal install in `/opt/traccar` (`tracker-server.jar`, `lib/`, `web/`,
`schema/`, `templates/`, `conf/`). Nothing secret is inside the image.

| File | What it is |
| --- | --- |
| `Dockerfile` | Multi-stage build: Gradle for the server, npm for the web app, a small Java runtime |
| `build.sh` | Builds and tags the image, pinning the exact traccar-web commit |
| `docker-compose.yml` | Production: one container, MySQL stays on the host |
| `docker-compose.test.yml` | Test environment: Traccar plus its own MySQL container |
| `traccar.xml.example` | Production `conf/traccar.xml` without passwords |
| `.env.example`, `.env.test.example` | Where the passwords, Wallet token and image tag go |

## 1. Install Docker on the server

Ubuntu 24.04, following Docker's own guide (https://docs.docker.com/engine/install/ubuntu/):

```sh
curl -fsSL https://get.docker.com | sh
docker compose version
```

## 2. Build an image

Build on the server itself, from a checkout of this repository:

```sh
git clone https://github.com/marouaneunix/traccar.git /root/traccar-docker-src
cd /root/traccar-docker-src
git checkout master && git pull
deploy/build.sh
```

`build.sh` prints the tag, for example `traccar-taxi:20261226-1430-72315d3-fea7b13`
(date, server commit, web commit). Other ways to call it:

```sh
deploy/build.sh v6.18.1-taxi1          # choose the tag yourself
WEB_REF=feat/enhance-design deploy/build.sh design-test   # another web branch or commit
```

The first build downloads Gradle and npm packages and takes several minutes. Later
builds reuse the download cache. To see what an image contains:

```sh
docker run --rm --entrypoint cat traccar-taxi:<tag> build-info.txt
```

## 3. Where configuration lives

Everything that changes per server sits next to the compose file, for example in
`/opt/traccar-docker/`:

```
/opt/traccar-docker/
  docker-compose.yml        copied from deploy/
  .env                      image tag, database login, Wallet token (chmod 600)
  conf/traccar.xml          non-secret settings, mounted read-only
  logs/                     tracker-server.log
  media/                    uploaded media
  data/                     only used by the built-in H2 database
```

The container runs with `CONFIG_USE_ENVIRONMENT_VARIABLES=true`, so any setting can come
from `.env` instead of `traccar.xml`: dots become underscores and the name is upper case
(`database.password` is `DATABASE_PASSWORD`, `wallet.token` is `WALLET_TOKEN`). A value in
`.env` wins over the same key in `traccar.xml`.

The Wallet token can also stay where it is today, in the server's `wallet_token`
attribute in the database. That one is used first, and `WALLET_TOKEN` is the fallback.

## 4. Production: MySQL on the host

`docker-compose.yml` uses `network_mode: host`. The container shares the server's network,
so:

- `localhost:3306` in `database.url` is the host's MySQL. MySQL needs no change to its
  `bind-address` or user grants.
- The web UI listens on host port 8082, where nginx already points.
- Device ports listen directly on the host (Teltonika on 5027).

```sh
mkdir -p /opt/traccar-docker/conf && cd /opt/traccar-docker
cp /root/traccar-docker-src/deploy/docker-compose.yml .
cp /root/traccar-docker-src/deploy/.env.example .env && chmod 600 .env
cp /root/traccar-docker-src/deploy/traccar.xml.example conf/traccar.xml
# edit .env: TRACCAR_TAG, DATABASE_USER, DATABASE_PASSWORD (and WALLET_TOKEN if used)
# stop the old service first, both cannot use port 8082: systemctl stop traccar
docker compose up -d
docker compose logs -f
```

Logs are in `logs/tracker-server.log`. `docker compose ps` shows the health check, which
calls `/api/health`.

**Without host networking.** If you prefer Docker's normal bridge network, replace
`network_mode: host` with `ports:` (`"8082:8082"`, `"5027:5027"`) plus
`extra_hosts: ["host.docker.internal:host-gateway"]`, and use
`jdbc:mysql://host.docker.internal:3306/...` as the URL. MySQL then has to listen on
the Docker bridge address (set `bind-address` to include `172.17.0.1`) and the MySQL user
must be allowed to connect from `172.%`. Host networking avoids both changes.

## 5. Test environment: its own MySQL container

```sh
mkdir -p /opt/traccar-test && cd /opt/traccar-test
cp /root/traccar-docker-src/deploy/docker-compose.test.yml .
cp /root/traccar-docker-src/deploy/.env.test.example .env.test && chmod 600 .env.test
# edit .env.test: TRACCAR_TAG, MYSQL_PASSWORD, MYSQL_ROOT_PASSWORD,
# and TRACCAR_WEB_PORT=18082, TRACCAR_TELTONIKA_PORT=15027 when production runs on the same server
C="docker compose -f docker-compose.test.yml --env-file .env.test"
$C up -d database
```

To test the upgrade against real data, load a copy of the production database before
Traccar starts for the first time:

```sh
$C exec -T database sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" traccar' < /root/backups/2026-12-26/<dump>.sql
$C up -d
$C logs -f traccar      # Liquibase runs the migrations from 6.12 to 6.18 here
```

To start again from scratch: `$C down -v` (this deletes the test database volume).

## 6. Opening other device ports

Since Traccar 6.18 the device ports are stored in the database table `tc_protocols`.
`protocols.enable` in `traccar.xml` (or `PROTOCOLS_ENABLE` in the test compose) only
decides which protocols are switched on the first time they are written there.

To open another protocol later:

1. Switch it on: as an administrator, `GET /api/protocols` lists every protocol with its
   port, and `PUT /api/protocols/{id}` with `"port"` and `"transport": "ALL"` enables it
   right away, with no restart.
2. Test compose only: add the port to `ports:` in `docker-compose.test.yml`
   (for example `- "5055:5055"` for OsmAnd). With host networking in production there is
   nothing to add.
3. Open the port in a firewall if you add one.

## 7. Upgrade

```sh
cd /root/traccar-docker-src && git pull && deploy/build.sh      # note the new tag
# back up the database first: migrations cannot be undone by going back to an older image
mysqldump --single-transaction traccar > /root/backups/traccar-$(date +%F).sql
cd /opt/traccar-docker
# set TRACCAR_TAG=<new tag> in .env
docker compose up -d
```

## 8. Roll back

```sh
docker images traccar-taxi          # older tags stay on the server until you remove them
# set TRACCAR_TAG=<previous tag> in .env
docker compose up -d
```

If the new version changed the database schema, an older image may not start on it.
In that case restore the backup taken before the upgrade, then start the previous tag.

Remove old images once you no longer need them: `docker image rm traccar-taxi:<tag>`.
