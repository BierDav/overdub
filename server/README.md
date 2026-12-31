# Deployment server

Optional. Overdub works with a [folder of plain files](../README.md#bring-it-to-the-app). Use this server if you want to give an update to a few devices first, watch how it does, and stop it.

- **Plan:** 1 %, then 10 %, then everybody. Or your staff first. Each step takes some hours and can wait for your approval.
- **It pauses by itself** if too many devices go back from the update, or if a signal of your app gets worse with it.
- **It tells you** in Slack, Mattermost, Discord or Matrix when it has paused by itself, or waits for your approval.
- **Take back** with one click. The server does not have your key and does not need it for that.
- **Try a branch** in the installed app, and go back to Main ([tracks](#tracks-for-branches)).
- **See** who runs what, and where an update crashes, down to its functions.
- **No setup of rights:** whoever can push to the repository of an app manages its rollouts.

[The proposal](../docs/proposals/rollouts.md) explains the protocol, and [ADR 0010](../docs/decisions/0010-optional-deployment-server.md) the reasons.

## Run it

```sh
openssl rand -hex 24   # the admin token; keep it, you sign in with it
docker run --restart unless-stopped -p 3000:3000 -v overdub:/data \
  -e OVERDUB_URL=https://overdub.example.com -e OVERDUB_ADMIN_TOKEN=… \
  ghcr.io/bierdav/overdub-server:main
```

Put a proxy with HTTPS in front of it, and let it limit how often one address may send a `check-in` or ask for `/<app>/tracks`: these come from the apps, so nobody has to sign in for them. Let it also limit `/api/auth/token`, or somebody could try out admin tokens quickly.

- **Memory:** 768 MB, with `-e JAVA_OPTS=-XX:MaxRAMPercentage=60`; without it, Java uses only a quarter for data. That was measured with two uploads of 60 MB at once, while 300 devices asked for a file of 20 MB and read it slowly. With 512 MB the slow downloads alone do no harm, but the two uploads ended the server in some of the runs. If it runs out of memory, it ends, so let something start it again.
- **Many devices at once:** a file is in memory once for all of them, and each slow download was measured to take up to 1.8 MB more. With gzip it would be twice as much, so updates go out without it. If a third of Java's memory is in use for downloads, the next device gets 503 with `Retry-After`, and asks again at its next `Updates.check`. Files up to 64 KB go out all the same, so a withdrawal always arrives. A device has its place until it has the whole file, goes away, or takes nothing for 10 seconds. With 768 MB, 57 devices can load a file of 20 MB at the same time. An update usually has only some KB: 1,000 devices got one within 5 seconds.
- **Files:** with PostgreSQL it writes none, and also runs with `--read-only`.
- **Health:** `/health` says `ok`, or answers with 503 if the database is away. Do not restart the server for that, it goes on when the database is back. For the question whether the server itself runs, ask for `/`.

The image is for amd64 and arm64. Without Docker, `./gradlew :backend:installDist` in this folder builds it into `backend/build/install/backend`. It needs Java 21.

| Variable | |
| --- | --- |
| `OVERDUB_URL` | where browsers and apps find the server |
| `OVERDUB_ADMIN_TOKEN` | signs in without a provider, also when that is down, and may do everything |
| `DATABASE_URL` | `postgres://user:password@host/name`, or `jdbc:sqlite:/data/overdub.db` |
| `HOST`, `PORT` | `127.0.0.1` and `3000`; the image listens on `0.0.0.0` |
| `OVERDUB_INTERNAL_HOOKS` | where [messages](#messages) may go in your own network, such as `http://hookshot:9000`. Several with commas |

## Sign in, with your repositories

The server uses OpenID Connect. With [Logto](https://logto.io) as the provider, the GitHub and Gitea accounts that a user has linked there come along, so all repositories are there after the sign-in, up to 1,000 on GitHub and 500 on Gitea. Those that contain a release of Overdub are at the top. For that, the server looks into the 40 of each account with the newest changes. The variables are the same as those of Schmäh:

| Variable | |
| --- | --- |
| `OAUTH_ISSUER`, `OAUTH_PROVIDER_NAME` | issuer URL and optional sign-in label |
| `OAUTH_CLIENT_ID`, `OAUTH_CLIENT_SECRET` | of the application at the provider. Its redirect URI is `<OVERDUB_URL>/api/auth/callback` |
| `OAUTH_SESSION_SECRET` | encrypts sessions. If it changes, everybody signs in again. Without it, the admin token is used |
| `OAUTH_SCOPES`, `OAUTH_REDIRECT_URI` | optional overrides |
| `GITEA_URL` | set to your Gitea origin to enable linked Gitea accounts |

The application at the provider needs the scope `identities` and refresh tokens, and the provider has to store the tokens of the Git accounts.

## Use it in an app

1. Connect the app in the console and paste its public key, the first of `publicKeys` in the build file. If the first key is ever lost or stolen, enter that of the backup key in the settings of the app, and follow [the list for that day](../README.md#when-a-key-is-stolen).
2. Use the address that the console shows, `https://overdub.example.com/<app>`, as `server` in `overdub { }`.
3. Publish. In GitHub Actions no token is needed, only `permissions: id-token: write`:

```sh
overdub update    # builds them for every release and target
overdub publish --key overdub.key --server https://overdub.example.com/shop
```

For one app, `publish` takes the exact files from the last successful `overdub update`. If several apps share the project or two computers build different targets, pass the files for one app explicitly, for example `overdub publish desktop.ovd iosArm64.ovd --key overdub.key --server https://overdub.example.com/shop`.

`overdub withdraw <build> --key overdub.key --server …` brings the shipped app back for everybody at once, without the steps of the plan. It needs your key and takes the place of the rollout that runs, so name all of its builds. The answer lists the builds that keep their updates. With `--retire-earlier-keys` the server refuses to leave any, unless you pass `--leave-others`. It also refuses a build that no app has asked for and that has no update. Whoever has not been there gets the withdrawal first, also if you have published something newer since.

Taking a rollout back returns to the app as it was shipped, also without earlier updates. If you have published some, pass the last one with `--before old/update.ovd`, one for each build.

The app asks at every start, and once more as soon as a new update has worked. So the server knows about it at once. With `checkNow = false` the app has to call `Updates.check()` itself.

## The signing keys

**The server never gets a key that it could use.** `overdub keygen --server …` and `overdub key save … --server …` encrypt the keys on your computer and send only the encrypted file. It is in the database, so it is in every backup of it. A [recovery code](../README.md#the-two-keys) opens it, and only the `overdub` command ever asks for one.

- **A new app** is connected without a public key, because `keygen` needs the server. Enter the first of `publicKeys` in the settings afterwards.
- **The console** has a red line as long as no copy says that it has the current key, and `overdub publish` says it as well. A copy only claims to have a key. Whether it opens, only `overdub key check --server …` can prove.
- **Nothing is replaced or deleted.** A token can add up to 20 copies, and whoever is signed in 20 more, so a thief with a token does not take the last place. Tokens for tracks and jobs of GitHub Actions cannot get them.
- **If somebody disconnects the app,** its copies stay for 30 days, with who did it and when. They are on the first page of the console for whoever can push to the repository, or has connected the app if it has none. The 30 days also go on in a backup: if you restore one that is older than that, the new server deletes them at its first start. Then take them from the table `key_copies` before you start it. If an app is missing there, for example because you can push to more than 1,000 repositories, sign in with the admin token: that shows those of everybody, up to 1,000, and of each account the oldest first.
- **Try your backup once:** start a second server with it, sign in, download `overdub.keys` and run `overdub key check --file …`.

Whoever takes over the running server can destroy the copies, so keep `overdub.keys` in a second place, too.

| | |
| --- | --- |
| `GET /<app>/keys` | all copies as one file, the newest one first. Only with a token of the app |
| `POST /<app>/keys` | adds one. Only with a token of the app |
| `GET /<app>/keys/claims` | which public keys they claim to have. Also from GitHub Actions |

## Android development APKs

Use [publish-apk](../docs/android-apk.md) with `--server`. A package and channel share a rollout across installed versions. APKs use the same groups, steps, pause and reporting as patches. An Android package replacement cannot be undone. Each upload needs temporary disk space up to 512 MiB in the JVM temporary directory. Give a read-only container a writable temporary mount for APK uploads. The database holds the APK in chunks.

An update and an APK go out next to each other, and each channel has its own rollout.

## Tracks for branches

A track is a build of a branch that people choose in the installed app, for example to try a pull request before it is merged. The server signs these builds itself, so a computer needs only a token to publish one. [Tracks](../docs/tracks.md) explains how an app gets them.

1. Make a token in the settings of the app and keep it like a key. It opens the keys that you give the server in the next step.
2. Give the server the key that Android knows the app by:

```sh
export OVERDUB_TOKEN=… OVERDUB_KEYSTORE_PASSWORD=…
overdub track setup --server https://overdub.example.com/shop --application-id com.example.shop \
  --version-code 2000000000 --keystore app.p12 --alias app
```

   From then on, an APK of Main needs the same `versionCode` and signer as well.
3. It prints the `publicKey` for `trackKey` in the app. The private one never leaves the server. If you run the setup again with the same token, the key stays the same.
4. Make a token for each computer that builds branches, with the token of the setup in `OVERDUB_TOKEN`. It can publish nothing to Main:

```sh
overdub track token --server https://overdub.example.com/shop laptop
```

**The server cannot sign by itself.** It has the keys only encrypted, and only these tokens open them. So a copy of the database or a backup is not enough to sign, and each app has tokens of its own. Whoever controls the running server can read a token when somebody uses it.

If the token of the setup is lost, run the setup with a new one and `--replace`. That makes a new `trackKey` and ends all tracks, so every computer needs a new token, and the app needs a build of Main with the new key before it takes tracks again. Updates of Main go on, because they have another key.

Whoever takes over a server with these keys can build an APK that Android takes for your app. They still cannot publish to Main, because the server does not have that key.

| | |
| --- | --- |
| `GET /<app>/track/<track>` | the page behind a link |
| `GET /<app>/tracks` | all tracks as JSON, for the app |
| `GET /<app>/main.apk` | the last APK of Main |
| `GET /<app>/tracks/base?branch=…` | which files the server has already from the build before. With a token |
| `POST /<app>/tracks/pull?branch=…&number=42&title=…` | shows the track as PR #42. With a token or from GitHub Actions |
| `POST /<app>/tracks/end?branch=…` | ends it. With a token or from GitHub Actions |
| `PUT /<app>/releases/<release>` | keeps the files of a release of Main for live previews, as a ZIP. With a token of the app or from GitHub Actions |
| `GET /<app>/releases`, `/<release>` | the last ten, only with a token |

The pages and the list are public like the files: whoever knows the address of an app sees the names of its branches.

A replaced APK is deleted after an hour, and that of an ended track after a day. A track ends by itself if nothing was published to it for 14 days. Of Main, the server keeps the last two APKs of each channel. The console still shows what happened.

**Upgrading from beta.9 or beta.10** adds three columns, five indexes and a table at the first start. An earlier server leaves the encrypted keys alone. Make a backup all the same. If you have to go back, the earlier server starts with the new database and goes on with it, with SQLite and with PostgreSQL. With PostgreSQL both may run at the same time while one replaces the other. The first upload to the earlier one after the new server has started can then fail once with error 500, because the table has new columns. Send it again. beta.9 took updates with any number, and beta.10 some that no app knows. The new server cuts names of updates that are very long, and deletes updates for builds with an ID that no app can have. If somebody has left gigabytes of them, its first start can take some minutes. It goes on where it was if you stop it. If the number is more than a day ahead of the time of the upload, nobody gets that update any more, and the console says so: if it is not yours, somebody has your key. An earlier server that you go back to is blocked by it again, so do not go back then. If you go back to an earlier server and publish there, publish once more after the next upgrade: the new server takes everything from an earlier one for older than its own. Until then the console cannot take that update back either.

**Upgrading from beta.5** changes the database at the first start. Make a backup before: the older server does not start with it any more.

## Messages

Each app has one address for messages in its settings. It gets one when a rollout pauses by itself or waits for approval, but not when a person has paused it. The settings can send a test message.

| Where | Address |
| --- | --- |
| [Slack](https://docs.slack.dev/messaging/sending-messages-using-incoming-webhooks/), [Mattermost](https://developers.mattermost.com/integrate/webhooks/incoming/) | the one of an incoming webhook |
| [Matrix](https://matrix-org.github.io/matrix-hookshot/latest/setup/webhooks.html) | what `!hookshot webhook overdub` answers |
| [Discord](https://docs.discord.com/developers/resources/webhook#execute-slack-compatible-webhook) | the one of a webhook, with `/slack` at the end |
| Your own program | it gets a `POST` with this, and answers with 200: |

```json
{
  "text": "“Fix” of Shop has paused by itself. 3 devices went back, 15 % of those that ran it. https://overdub.example.com/#/rollouts/6f1c…",
  "event": "paused",
  "app": "shop",
  "id": "0b9e…",
  "rollout": "6f1c…",
  "title": "Fix",
  "reason": "3 devices went back, 15 % of those that ran it.",
  "link": "https://overdub.example.com/#/rollouts/6f1c…"
}
```

`event` is `paused`, `waiting` or `test`. A test has only `text`, `event` and `app`.

If nobody answers within ten seconds, or with something else than 200 to 299, the server tries it five more times, the last time after more than five hours. It stops as soon as somebody has dealt with the rollout. The console shows at the rollout that a message has not arrived. If the server is stopped just while it sends one, it can arrive twice, with the same `id`.

Whoever can push to the repository can enter an address. So it has to begin with `https://` and lead to the public internet, and redirects are not followed. If your chat is in your own network, allow it with `OVERDUB_INTERNAL_HOOKS`: the beginning of its address, up to the port. The address often contains a secret. Only those who manage the app see it, but it is readable in the database.

## The desktop console

`./gradlew :desktop:run` in this folder starts the same console as an app. In the browser, click on your name and choose “Use the desktop app” to sign it in. It is itself an app with Overdub: with `-Doverdub.key=<public key> -Doverdub.server=<address of the app>` it takes its updates from a deployment server.

## Work on it

| Folder | |
| --- | --- |
| `backend` | Ktor, with SQLite or PostgreSQL |
| `shared` | what both sides send to each other |
| `ui` | the console, in Compose |
| `web`, `desktop` | the two apps around it |

```sh
./gradlew :backend:run                    # with OVERDUB_ADMIN_TOKEN=test
./gradlew :backend:test -Pconsole=off     # without building the web console
OVERDUB_TEST_DATABASE=postgres://… ./gradlew :backend:test   # deletes the apps in it
```

With Docker, build the image and try it from outside. CI does the same for every pull request:

```sh
./gradlew :backend:installDist
docker build -f Dockerfile -t overdub-server .. && ./try-image.sh overdub-server
```
