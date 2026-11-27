# bond-backend

Spring Boot 3 / Java 21 REST API for a bond POC on the ERC-3643 (T-REX) standard, on Sepolia.
It deploys a bond deal, whitelists investors, mints bonds and settles bonds against cash (EURd) with an investor.

One wallet plays every institutional role: **Platform Admin = Registrar = B&D** (bookrunner / dealer). It is an
AWS KMS key (or a private key for local testing). The backend has **no investor keys**: an investor's only
transaction (the EURd approval) is built by the backend and signed by the investor in its own wallet (e.g. MetaMask).

---

## 1. How to run

### Prerequisites
- **JDK 21** (the jar does not run on JDK 17) and **Maven 3.9+**
- An **AWS KMS key** of type `ECC_SECG_P256K1`, with AWS credentials available to the default AWS SDK chain
  (e.g. `aws configure`), **or** a private key for `SIGNER_TYPE=private-key`
- Sepolia ETH on the admin wallet (the deploy API tells you the address and how much is needed)
- Nothing from the contracts repo: the compiled contracts are bundled in `src/main/resources/artifacts/`

### Configuration
Copy `.env.example` to `.env` in this folder (it is git-ignored) and fill it in:

| Variable | Meaning |
|---|---|
| `SEPOLIA_RPC_URL` | Sepolia JSON-RPC endpoint |
| `SIGNER_TYPE` | `kms` (default) or `private-key` |
| `KMS_KEY_ID`, `AWS_REGION` | the KMS key used as admin / registrar / B&D (for `kms`) |
| `ADMIN_PRIVATE_KEY` | only for `SIGNER_TYPE=private-key` |
| `SERVER_PORT` | optional, default `8080` |

Never commit `.env` or share it in chat: it holds the admin key.
Deal defaults (token name, supply limit, price per bond, EURd per wallet) are in `src/main/resources/application.yml`
under `app.deal` and can be overridden in each deploy request.

### Start the server
```
cd backend
mvn spring-boot:run
```
or build a jar once and run it:
```
mvn clean package -DskipTests
java -jar target/bond-backend-0.0.1-SNAPSHOT.jar
```
If `java -version` shows 17, point `JAVA_HOME` to a JDK 21 first.

Open **Swagger UI**: http://localhost:8080/swagger-ui.html - every API below can be tried from there.

### Run against a local Hardhat node instead of Sepolia
```
SIGNER_TYPE=private-key ADMIN_PRIVATE_KEY=<hardhat account #0 key> SEPOLIA_RPC_URL=http://127.0.0.1:8545 mvn spring-boot:run
```
Never use Hardhat's public test keys on Sepolia.

---

## 2. The flow at a glance

```
1. POST /api/deployments              admin   deploys the deal, WHITELISTS the investors, gives them EURd
2. POST /api/bonds/mint                B&D     mints bonds to itself, lets the DVD manager move them
3. POST /api/settlements/cash-approval investor approves its EURd to the DVD manager (signed in its own wallet)
4. POST /api/settlements               B&D     swaps bonds -> investor and EURd -> B&D in one transaction
```
Steps 2-4 take an optional `"tokenAddress"` to work on an older deal (`GET /api/deployments` lists all deals);
without it they use the latest one. Only one deploy / mint / settlement runs at a time (HTTP 409 otherwise),
because they all send from the same admin wallet.

---

## 3. Deploy API - `POST /api/deployments`

```json
{ "whitelistAddresses": ["0xInvestor1...", "0xInvestor2..."], "tokenName": "ACME Bond 2026" }
```
Optional fields: `tokenSymbol`, `supplyLimit`, `pricePerBondEurd`, `fundPerWalletEurd`.

A deployment takes a few minutes, so it runs in the background: the response is a `jobId`. Poll
`GET /api/deployments/jobs/{jobId}` until `status` is `SUCCEEDED` (or `FAILED`, with the error and the failed step).
The result contains every address of the deal (`token`, `identityRegistry`, `compliance`, `cashToken`, `dvd`, ...).

What it does, in order (`DeploymentService.deploy`):

| Step | What happens |
|---|---|
| Pre-flight | Checks the request, builds the whitelist, decides which platform contracts can be reused, checks the token name is still free (HTTP 409 if not). Nothing is sent yet. |
| **Step 0** | Estimates the gas of the whole deployment and checks the admin wallet has enough ETH (HTTP 400 with the needed amount if not). |
| **Steps 1-6** | The shared **platform**, deployed **once per chain** and reused afterwards: T-REX implementation contracts, `TREXImplementationAuthority`, ONCHAINID `IdFactory` + `TREXFactory`, `TREXGateway`, `SupplyLimitModule`, `MockCashToken` (EURd) and `DVDTransferManager`. Saved in `implementations-state.json`. |
| **Step 7** | Deploys the **deal** through the gateway (`deployTREXSuite`): the bond token, its identity registry and its compliance (with the supply limit). |
| **Step 8** | **Whitelisting** (see below). |
| Funding | Mints `fundPerWalletEurd` EURd test cash to every investor, so they can pay for bonds. |

The deal is saved in `deployment-state.json` (all deals, newest last).

A token name can be deployed only once per admin (the factory uses it in the CREATE2 salt), so every deployment
needs a new `tokenName`. If a deployment fails after Step 7, deploy again with a new name.

### Where whitelisting happens
In **Step 8** of the deploy API (`DeploymentService.deploy` -> `ContractClient.batchRegisterIdentity`).
The admin, as registrar, calls `batchRegisterIdentity` on the **deal's identity registry** with:
- the admin / B&D wallet (always added, it holds the bonds before they are sold), and
- every address in `whitelistAddresses` (duplicates removed).

Only wallets registered there can hold the bond token; the token's transfer checks reject anyone else. That is why
settlement and cash-approval refuse an investor that is not whitelisted in that deal. Each deal has its own
identity registry, so an investor must be in `whitelistAddresses` of every deal it wants to buy.

---

## 4. Mint API - `POST /api/bonds/mint`

```json
{ "tokenAddress": "0xBondToken...", "amount": 3000 }
```
`{}` mints the full supply limit of the latest deal. What it does (`BondService.mintToBnd`), all signed by B&D:

1. **Step 9a** - mints `amount` bonds **to the B&D wallet** (not to investors; they get bonds at settlement).
   The supply limit module rejects minting beyond the deal's supply limit.
2. **Step 9b** - unpauses the token if it is paused (a new T-REX token starts paused).
3. **Step 10b** - B&D approves the **DVD manager** for its whole bond balance, so the DVD manager can deliver the
   bonds during settlement.

---

## 5. Approve API - `POST /api/settlements/cash-approval`

```json
{ "tokenAddress": "0xBondToken...", "investorAddress": "0xInvestor...", "bonds": 10 }
```
Give **either** `bonds` (amount = bonds x price per bond) **or** `amountEurd`, not both.

The investor must allow the **DVD manager** of the deal to take its EURd. Only the investor can sign that, and the
backend has no investor keys, so this API **sends nothing**: it builds the `approve(dvdManager, amount)` call on the
EURd token as an **unsigned EIP-1559 transaction** (`from`, `to`, `data`, `nonce`, `gas`, fees,
`unsignedRawTransaction`, `signingHash`).

It first checks the investor is whitelisted and has some ETH for gas. The response also shows the investor's current
EURd balance and current allowance.

Then the investor:
- signs and sends it with its wallet (e.g. MetaMask `eth_sendTransaction` with the returned fields), or
- signs it offline and posts the signed hex to `POST /api/transactions/broadcast` `{"signedTransaction": "0x..."}`.

`tokenAddress` is the **bond token** of the deal; it is used to find the deal's EURd token and DVD manager.

---

## 6. Settlement API - `POST /api/settlements`

```json
{ "tokenAddress": "0xBondToken...", "investorAddress": "0xInvestor...", "bonds": 10 }
```
Sells `bonds` bonds from B&D to the investor for `bonds x price per bond` EURd (delivery versus payment).
The investor sends no transaction here, and the backend **never approves anything**; it only checks the approvals.

What it does (`SettlementService.settle`):

1. **Checks** - nothing is sent if any fails (HTTP 400 with the reason):
   - the investor is whitelisted in the deal,
   - B&D holds enough bonds and has approved them to the DVD manager (done by the mint API),
   - the investor holds enough EURd and has approved enough to the DVD manager (done by the approve API).
2. **Step 11** - B&D calls `initiateDVDTransfer` on the DVD manager: the offer (bonds, investor, EURd amount).
3. **Step 12** - B&D calls `takeDVDTransfer` (allowed because B&D is the token agent). In **one transaction** the DVD
   manager moves the bonds B&D -> investor and the EURd investor -> B&D. Either both move or nothing moves.
   If this step fails, the offer is cancelled and an error is returned.

The response contains the `transferId` and the new bond and EURd balances of the investor and B&D.

---

## 7. Other APIs

| API | Purpose |
|---|---|
| `GET /api/deployments` | All deployed deals |
| `GET /api/deployments/current` | The latest deal |
| `GET /api/deployments/jobs/{jobId}` | Progress of a deployment |
| `POST /api/transactions/broadcast` | Sends a transaction an investor signed outside the backend |

---

## 8. How the code is organised

```
api/       REST controllers (HTTP in / JSON out). No business logic.
service/   What happens, step by step:
             DeploymentService  POST /api/deployments - pre-flight, steps 1-8 and EURd funding
             PlatformService    steps 1-6: decide what can be reused, deploy only what is missing
             BondService        POST /api/bonds/mint
             CashApprovalService POST /api/settlements/cash-approval (unsigned investor transaction)
             SettlementService  POST /api/settlements
             PlatformStore / StateStore   the two JSON files (platform per chain / deals)
             JobService / StepRecorder    runs a deployment in the background and records its steps
model/     Plain data: PlatformContracts (platform addresses; null = still to deploy), Amounts (EURd / ETH formatting)
chain/     Everything blockchain-specific:
             ContractClient     one Java method per contract function (the only class services call)
             GasEstimator       gas of a deployment before anything is sent (Step 0)
             ChainClient        JSON-RPC: sign, send, wait for receipt, retry, consistent reads
             Abi / ArtifactStore / *Signer   ABI encoding, bundled bytecode, KMS or private-key signing
```

### Reuse of the platform (steps 1-6)
Saved per chain in `implementations-state.json` (path: `IMPLEMENTATIONS_FILE`). A contract is deployed again only if
its saved address has no code on-chain (e.g. a reset local node), a contract it depends on was redeployed, or the
admin wallet changed. Delete the file to force a fresh platform.

### Public RPC endpoints
Load-balanced endpoints answer from several nodes, some a block behind. After the backend mines a transaction,
every read, `eth_getCode` and gas estimate is made at a block at least as new as that transaction (retrying until a
node has it), so it never works on a state that misses its own previous transaction.

### Updating contract artifacts
After changing a contract, run `npx hardhat compile` in the contracts repo and copy the changed `{Name}.json` from
`artifacts/...` (ONCHAINID ones from `node_modules/@onchain-id/solidity/artifacts/...`) into the matching folder under
`src/main/resources/artifacts/`.
