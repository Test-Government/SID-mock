# SID MOCK
[![Docker Image CI](https://github.com/Test-Government/SID-mock/actions/workflows/docker-image.yml/badge.svg)](https://github.com/Test-Government/SID-mock/actions/workflows/docker-image.yml) [![Run tests](https://github.com/Test-Government/SID-mock/actions/workflows/run-tests.yml/badge.svg)](https://github.com/Test-Government/SID-mock/actions/workflows/run-tests.yml)

Java application to act as local replacement for [SID DEMO](https://github.com/SK-EID/smart-id-documentation/wiki/Environment-technical-parameters#demo-parameters).
Built Docker images are pushed to [Docker Hub](https://hub.docker.com/repository/docker/nortal/sid-mock)

## Mocked endpoints

* **Certificate choice session**
  * POST /smart-id-rp/v2/certificatechoice/etsi/{identifier}
  * POST /smart-id-rp/v2/certificatechoice/document/{documentnumber}
* **Authentication session**
  * POST /smart-id-rp/v2/authentication/etsi/{identifier}
  * POST /smart-id-rp/v2/authentication/document/{documentnumber}
* **Signing session**
  * POST /smart-id-rp/v2/signature/etsi/{identifier}
  * POST /smart-id-rp/v2/signature/document/{documentnumber}
* **Session status**
  * GET /smart-id-rp/v2/session/{sessionId}

## Usage
### Requirements
* Docker
* Docker Compose

### Using image from Docker Hub
```
# running SID mock
docker compose up 
# or
docker compose up sid-mock-service 
```

### On Kubernetes
[`helm/sid-mock`](helm/sid-mock/README.md) is a Helm chart of the image: the mock, its configuration and a small
Valkey as its session store, all as pods that meet the Pod Security "restricted" profile. It is not published:
install it from a checkout.

## MockData (Users)
Predefined accounts list should mostly match [SID DEMO test accounts list](https://github.com/SK-EID/smart-id-documentation/wiki/Environment-technical-parameters#accounts).

As of 2024.01.18 the accounts list matches [SID DEMO test accounts @2024.01.18](https://github.com/SK-EID/smart-id-documentation/wiki/Environment-technical-parameters/55263761c9db0845e499fb776a7de1c9181b75ae)
with the following exceptions:

* Additional accounts:
  * Custom (have never existed in SID DEMO):
    * PNOBB-0303039903 (follows Barbados NRN format YYMMDDRRRR)
    * PNOIS-30303039903 (does not follow Icelandic identification number format)
  * Legacy (no longer exist in SID DEMO) 
    * PNOEE-39912319997 
    * PNOLT-39912319997 
    * PNOLV-010404-29990 
    * PNOLV-329999-99805
* Data mismatch:
  * Unlike DEMO, mocks signing certificates don't include users birthdate

All certificates for 'OK' response have been created with document number suffix "MOCK-Q".

### OCSP
In order to support [OCSP](https://en.wikipedia.org/wiki/Online_Certificate_Status_Protocol) validation
every new/updated user certificate needs to be uploaded to: https://demo.sk.ee/upload_cert/index.php

**Note:** only applies for user certificates with OCSP URL pointing at SK demo.

### Configuration

```yml
sid-mock:
  delay: 1s
  expiration: 5m
  store-session-init-requests: false
  override-document-number: false
  pki-url: http://localhost:8082 # optional
```
| configuration key                    | description                                                                                                                                                                                                                                                                                                                                                                                                                             |
|--------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| sid-mock.delay                       | Minimum how long mock will wait before completing session.                                                                                                                                                                                                                                                                                                                                                                              |
| sid-mock.expiration                  | How long mock will retain a session and its generated response.                                                                                                                                                                                                                                                                                                                                                                         |
| sid-mock.store-session-init-requests | Whether mock will store session init request info (how long is defined by expiration key)                                                                                                                                                                                                                                                                                                                                               |
| sid-mock.override-document-number    | Applies to /documentnumber/ endpoints.<br/> If **true**, mock uses provided document number (with valid format) in response body. **Note! this will not change the document number in certificate and therefore creates a mismatch.**<br/> If **false**, mock permits only document numbers ending in "**MOCK-Q**" (matches embedded certificates).<br/> For other endpoints mock always returns document number with "MOCK-Q" suffix.  |
| sid-mock.pki-url                     | Optional. Base URL of the [ee-eid-test-pki](https://github.com/Test-Government/ee-eid-test-pki) management API. When set, user certificates and keys come from that PKI instead of the embedded keystores, see [Certificates from ee-eid-test-pki](#certificates-from-ee-eid-test-pki). |


### Certificates from ee-eid-test-pki
By default the mock answers with the embedded certificates, which are issued by SK's `TEST of EID-SK 2016` and
share one key; their OCSP is SK demo (see [OCSP](#ocsp)).

With `sid-mock.pki-url` set, the mock takes each user's certificate **and key** from the
[ee-eid-test-pki](https://github.com/Test-Government/ee-eid-test-pki) management API, CA `community-eidq2024e`
(`COMMUNITY TEST of SK ID Solutions EID-Q 2024E`). A signature made through the mock then validates against that
PKI's chain, and its OCSP and CRL are the PKI's own, so nothing outside the test setup is called.

* On the first use of an identifier the mock downloads the leaf as PKCS#12 and issues the identity first if the
  PKI does not have it. It keeps certificate and key for the life of the process: restart the mock after the PKI
  has lost its identities.
* The first use takes as long as the PKI's key generation (seconds with RSA-6144), and the PKI's OCSP responder
  learns a new certificate about a second after issuing. Before a test run, call each identifier once
  (a certificate choice session is enough).
* The identifier must give an 11-digit personal code once separators are removed (`PNOLV-030303-10012` becomes
  `03030310012` with country `LV`). Others, such as `PNOBB-0303039903`, get HTTP 500.
* The users list decides the response type; the certificates have the name `TESTNUMBER,OK` and the
  document number suffix "MOCK-Q" for every identifier.

In addition, it is possible to edit or override predefined users list and their responses.

For this, there are the following endpoints:

#### /users/{identifier}
| Method | Action                                    |
|--------|-------------------------------------------|
| GET    | Get user.                                 |
| PUT    | Add new user. 500 if user already exists. |
| POST   | Edit **existing** user.                   |
| DELETE | Delete **existing** user.                 |

#### /users
| Method | Action                                          |
|--------|-------------------------------------------------|
| GET    | Get all users.                                  |
| PUT    | Add multiple new users. 500 if any duplicates.  |
| POST   | Edit multiple users. Add if user doesn't exist. |
| DELETE | Delete multiple users.                          |

#### /users/reset
| Method | Action                          |
|--------|---------------------------------|
| GET    | Reset users to predefined list. |


## Development
### Requirements
* Java  17
* Redis is running on default port (6379).
    ```
    docker run -p 6379:6379 redis 
    ```
### Checks that need no Docker
```
devbox run ci
```
[Devbox](https://www.jetify.com/devbox) brings the tools (`devbox.json`) and `scripts/ci.sh` is the gate:
shellcheck, hadolint, actionlint and `scripts/chart.sh`, which lints, renders, validates and unit-tests
`helm/sid-mock` and holds it to the mock (the port, the configuration keys and their defaults, the image's
name). `helm/sid-mock/README.md` is written by helm-docs from `README.md.gotmpl` and `values.yaml`: change
those and commit what the gate regenerates. The mock's own tests are `./gradlew test` and need Docker.

### Continuous building during development
```
./gradlew run -t
```

### Build Docker image locally
1. Download repo
2. Build image
```
# building local SID mock image
docker build -t nortal/sid-mock:latest .
```
3. Run image
```
# running SID mock
docker compose up 
# or
docker compose up sid-mock-service 
```
**Note:** docker-compose is using "nortal/sid-mock:latest" as image name

## Improvements 
Listed under [GitHub issues](https://github.com/Test-Government/SID-mock/labels/enhancement)
