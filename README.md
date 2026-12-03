# bond-backend

Spring Boot 4 / Java 21 REST API for a bond POC on the ERC-3643 (T-REX) standard, on any EVM chain (developed on a public testnet, runs on a local Hardhat / Besu node too).
It deploys a bond deal, whitelists investors, mints bonds and settles bonds against cash (a stablecoin, the **cash token**) with an investor.

One wallet plays every institutional role: **Platform Admin = Registrar = B&D** (bookrunner / dealer). It is an
AWS KMS key (or a private key for local testing). The backend has **no investor keys**: an investor's only
transaction (the cash approval) is built by the backend and signed by the investor in its own wallet (e.g. MetaMask).

---

## 1. How to run

### Prerequisites
- **JDK 21** (the jar does not run on JDK 17) and **Maven 3.9+**
- An **AWS KMS key** of type `ECC_SECG_P256K1`, with AWS credentials available to the default AWS SDK chain
  (e.g. `aws configure`), **or** a private key for `SIGNER_TYPE=private-key`
- ETH of the chain on the admin wallet (the deploy API tells you the address and how much is needed)
- Nothing from the contracts repo: the compiled contracts are bundled in `src/main/resources/artifacts/`

### Configuration
Copy `.env.example` to `.env` in this folder (it is git-ignored) and fill it in:

| Variable | Meaning |
|---|---|
| `EVM_RPC_URL` | JSON-RPC endpoint of the EVM chain (e.g. an Alchemy / Infura URL of a testnet, or a local node) |
| `SIGNER_TYPE` | `kms` (default) or `private-key` |
| `KMS_KEY_ID`, `AWS_REGION` | the KMS key used as admin / registrar / B&D (for `kms`) |
| `ADMIN_PRIVATE_KEY` | only for `SIGNER_TYPE=private-key` |
| `SERVER_PORT` | optional, default `8080` |
| `RPC_PROXY_HOST`, `RPC_PROXY_PORT` | optional HTTP proxy for the RPC connection (e.g. a corporate network); empty host = direct |
| `RPC_PROXY_USERNAME`, `RPC_PROXY_PASSWORD` | optional proxy credentials (sent when the proxy asks for them) |
| `GAS_STRATEGY` | `auto` (default), `static` or `dynamic` - see "Gas" below |
| `GAS_PRIORITY_FEE_GWEI` | static gas only: priority fee (tip) per gas, default `1.5` (dynamic gas uses the node's `eth_maxPriorityFeePerGas`) |
| `GAS_DYNAMIC_MAX_FEE_GWEI`, `GAS_LIMIT_BUFFER_PERCENT` | dynamic gas: cap on the max fee and tip (default `100` gwei, spike protection); gas limit = estimate + buffer (default `25`) |
| `STATIC_GAS_LIMIT`, `STATIC_MAX_FEE_GWEI` | static gas: gas limit and max fee of every transaction (defaults 15,000,000 / 20) |
| `APPROVAL_LISTENER_ENABLED` | `true` (default): the approval event listener starts with the app (needs `EVM_RPC_URL`) - see "Approval event listener" |
| `APPROVAL_LISTENER_STRATEGY`, `EVM_WS_URL` | `polling` (default) or `websocket` (push subscription; needs the node's WebSocket URL) |
| `APPROVAL_LISTENER_POLL_INTERVAL_MS` | polling: how often `eth_getLogs` runs; always: how often the watched contracts are re-checked (default `12000`) |
| `APPROVAL_LISTENER_START_BLOCK` | first run only: block to start from (empty = current block; older ones via `POST /api/approvals/backfill`) |
| `APPROVAL_LISTENER_BATCH_SIZE`, `APPROVAL_LISTENER_EXTRA_CONTRACTS` | blocks per `eth_getLogs` call of the catch-up and backfill (default `99`); extra ERC-20 contracts to watch (comma-separated) |
| `RECONCILE_ENABLED`, `RECONCILE_INTERVAL_MS` | `true` (default): the factory reconciliation runs hourly (first run 30 s after start) - see "Factory reconciliation" |
| `RECONCILE_START_BLOCK` | first scan only: block to start from (empty = the factory's saved deployment block; set it for a platform saved before that block was recorded) |
| `RECONCILE_ORPHAN_POLICY`, `RECONCILE_DETAILS_POLICY`, `RECONCILE_MISSING_POLICY` | what to do on a difference: `flag` / `ignore` / `remove`; `chain-wins` / `report-only`; `import` / `report-only` |
| `DB_URL`, `DB_USERNAME`, `DB_PASSWORD` | optional: Postgres for the stored events; leave unset for the embedded H2 file database in `./data` |

Never commit `.env` or share it in chat: it holds the admin key.
Deal defaults (token name, supply limit, price per bond, cash per wallet) are in `src/main/resources/application.yml`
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

The **approval event listener** starts together with the server (when `EVM_RPC_URL` is set and `APPROVAL_LISTENER_ENABLED` is not `false`).
Check it with `GET /api/approvals/listener`; the stored events are at `GET /api/approvals`.

### Run against a local Hardhat node
```
SIGNER_TYPE=private-key ADMIN_PRIVATE_KEY=<hardhat account #0 key> EVM_RPC_URL=http://127.0.0.1:8545 mvn spring-boot:run
```
Chain id 31337 is a local chain, so static gas is used (see "Gas"). Never use Hardhat's public test keys on a public chain.

---

## 2. The flow at a glance

```
1. POST /api/deployments              admin   deploys the deal, WHITELISTS the investors, gives them test cash
2. POST /api/bonds/mint                B&D     mints bonds to itself, lets the DVD manager move them
3. POST /api/settlements/cash-approval investor approves its cash to the DVD manager (signed in its own wallet)
4. POST /api/settlements               B&D     swaps bonds -> investor and cash -> B&D in one transaction
```
Steps 2-4 take an optional `"tokenAddress"` to work on an older deal (`GET /api/deployments` lists all deals);
without it they use the latest one. Only one deploy / mint / settlement runs at a time (HTTP 409 otherwise),
because they all send from the same admin wallet.

---

## 3. Deploy API - `POST /api/deployments`

```json
{ "whitelistAddresses": ["0xInvestor1...", "0xInvestor2..."], "tokenName": "ACME Bond 2026" }
```
Optional fields: `tokenSymbol`, `supplyLimit`, `pricePerBond`, `cashPerWallet` (cash amounts in whole tokens, e.g.
`99.9`; see "Cash token" below).

A deployment takes a few minutes, so it runs in the background: the response is a `jobId`. Poll
`GET /api/deployments/jobs/{jobId}` until `status` is `SUCCEEDED` (or `FAILED`, with the error and the failed step).
The result contains every address of the deal (`token`, `identityRegistry`, `compliance`, `cashToken`, `dvd`, ...).

What it does, in order (`DeploymentService.deploy`):

| Step | What happens |
|---|---|
| Pre-flight | Checks the request, builds the whitelist, decides which platform contracts can be reused, checks the token name is still free (HTTP 409 if not). Nothing is sent yet. |
| **Step 0** | Estimates the gas of the whole deployment and checks the admin wallet has enough ETH (HTTP 400 with the needed amount if not). |
| **Steps 1-6** | The shared **platform**, deployed **once per chain** and reused afterwards: T-REX implementation contracts, `TREXImplementationAuthority`, ONCHAINID `IdFactory` + `TREXFactory`, `TREXGateway`, `SupplyLimitModule`, `MockCashToken` (test cash) and `DVDTransferManager`. Saved in `implementations-state.json`. |
| **Step 7** | Deploys the **deal** through the gateway (`deployTREXSuite`): the bond token, its identity registry and its compliance (with the supply limit). |
| **Step 8** | **Whitelisting** (see below). |
| Funding | Mints `cashPerWallet` test cash to every investor, so they can pay for bonds. |

The deal is saved in `deployment-state.json` per chain id (all deals, newest last). The API only sees the deals of the
chain `EVM_RPC_URL` points at; deals of an older file without chain ids are assigned to the first chain on which their
token has contract code.

A token name can be deployed only once per admin (the factory uses it in the CREATE2 salt), so every deployment
needs a new `tokenName`. If a deployment fails after Step 7, deploy again with a new name.

### Where whitelisting happens
In **Step 8** of the deploy API (`DeploymentService.deploy` -> `IdentityRegistry.batchRegisterIdentity`).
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
Give **either** `bonds` (amount = bonds x price per bond) **or** `cashAmount` (whole tokens), not both.

The investor must allow the **DVD manager** of the deal to take its cash. Only the investor can sign that, and the
backend has no investor keys, so this API **sends nothing**: it builds the `approve(dvdManager, amount)` call on the
cash token as an **unsigned EIP-1559 transaction** (`from`, `to`, `data`, `nonce`, `gas`, fees,
`unsignedRawTransaction`, `signingHash`).

It first checks the investor is whitelisted and has some ETH for gas. The response also shows the investor's current
cash balance and current allowance, with the cash token's `cashSymbol` and `cashDecimals`.

Then the investor:
- signs and sends it with its wallet (e.g. MetaMask `eth_sendTransaction` with the returned fields), or
- signs it offline and posts the signed hex to `POST /api/transactions/broadcast` `{"signedTransaction": "0x..."}`.

`tokenAddress` is the **bond token** of the deal; it is used to find the deal's cash token and DVD manager.

---

## 6. Settlement API - `POST /api/settlements`

```json
{ "tokenAddress": "0xBondToken...", "investorAddress": "0xInvestor...", "bonds": 10 }
```
Sells `bonds` bonds from B&D to the investor for `bonds x price per bond` cash (delivery versus payment).
The investor sends no transaction here, and the backend **never approves anything**; it only checks the approvals.
The investor's cash approval must match the settlement **exactly** (`bonds x price`): a smaller one is refused, and so
is a larger one, so an approval made for 10 bonds can never be used to buy 5 or to keep a left-over allowance for a later
purchase. To change the number of bonds, approve again (`POST /api/settlements/cash-approval` replaces the old approval).

An approval is also bound to **one deal**. On-chain an allowance only says "the DVD manager may move this investor's
cash", and all deals share one cash token and one DVD manager, so an approval made for one deal's bonds could otherwise
buy another deal's. The backend therefore records every approval it builds (investor, bond token, amount) in
`cash-approvals.json` next to the deployment state file (git-ignored). A settlement is refused unless a recorded
approval exists for exactly that deal and amount, and it uses the record up. An investor has one allowance slot, so
approving for another deal replaces the previous record (per chain). An approval signed without this API has no record
and cannot be used for a settlement. Records of an older file without chain ids are dropped: the investor approves again.

What it does (`SettlementService.settle`):

1. **Checks** - nothing is sent if any fails (HTTP 400 with the reason):
   - the investor is whitelisted in the deal,
   - B&D holds enough bonds and has approved them to the DVD manager (done by the mint API),
   - the investor holds enough cash and has approved enough to the DVD manager (done by the approve API).
2. **Step 11** - B&D calls `initiateDVDTransfer` on the DVD manager: the offer (bonds, investor, cash amount).
3. **Step 12** - B&D calls `takeDVDTransfer` (allowed because B&D is the token agent). In **one transaction** the DVD
   manager moves the bonds B&D -> investor and the cash investor -> B&D. Either both move or nothing moves.
   If the swap reverts, nothing moved: the offer is cancelled and HTTP 502 is returned (saying so if the cancel failed
   too, i.e. the offer may still be open). If the swap was sent but is not confirmed in time (or the node cannot be
   asked), it may still be mined: the offer is **not** cancelled, the approval is kept, and HTTP 504 names the
   transaction to check before settling again.

The response contains the `transferId` and the new bond and cash balances of the investor and B&D
(`cashSymbol`, `cashAmount`, `investorCashBalance`, `bndCashBalance`).

### Cash token
Settlement pays in an ERC-20 stablecoin, the deal's **cash token**. Step 6 deploys a test one (`MockCashToken`,
symbol `EURd`, a test euro stablecoin), but nothing assumes its symbol or number of decimals: `CashTokens` reads
`decimals()` and `symbol()` from the contract (once per address) and every cash amount in the API (`pricePerBond`,
`cashPerWallet`, `cashAmount`, balances in responses) is in whole tokens, converted with those decimals. So 99.9 is
`99900000` raw units for a 6-decimal token and `99900000000000000000` for an 18-decimal one. An amount with more
decimals than the token has is rejected (HTTP 400).

---

## 7. Other APIs

| API | Purpose |
|---|---|
| `GET /api/deployments` | All deployed deals |
| `GET /api/deployments/current` | The latest deal |
| `GET /api/deployments/jobs/{jobId}` | Progress of a deployment |
| `POST /api/transactions/broadcast` | Sends a transaction an investor signed outside the backend |
| `GET /api/approvals` | Stored ERC-20 Approval events (see "Approval event listener" below) |
| `POST /api/approvals/backfill` | Scans a block range for approval events and stores the missing ones |
| `GET /api/approvals/listener` | State of the approval listener |
| `POST /api/reconciliation/run` | Runs the factory reconciliation now (409 while a deployment / mint / settlement runs) |
| `GET /api/reconciliation/last` | The last run and the findings still open |
| `GET /api/reconciliation/findings` | Findings, newest first (`status=OPEN` or `RESOLVED`, `offset`, `size` up to 500) |
| `POST /api/reconciliation/deals/{token}/price` | Sets the price per bond of an imported deal, `{"pricePerBond": 99.9}` |

### Factory reconciliation
Once an hour (and on `POST /api/reconciliation/run`) `bondpoc.reconcile.ReconcileService` compares what the backend
saved with the chain, read-only: it scans the events of the TREXFactory and the TREXGateway from its own checkpoint
(`factory-reconcile`), checks that the factory is still owned by the gateway, that the admin is still a deployer and
that public deployment is off, and compares every deal our admin created with the saved deals. Differences become
findings (`OPEN` / `RESOLVED`); what is repaired is set by `RECONCILE_*_POLICY`: a deal missing locally is imported
(its price is unknown, so settlement and cash approval are refused until `POST /api/reconciliation/deals/{token}/price`),
differing details take the chain's values, a saved deal without contract code is flagged. Full description:
[docs/reconciliation.md](docs/reconciliation.md).

Saved deals and cash approvals are kept per chain id: the API only sees the deals of the chain `EVM_RPC_URL` points
at, so the reconciliation cannot take another chain's deals for orphans.

### Approval event listener
The backend listens for ERC-20 `Approval(owner, spender, value)` events on the **cash token of every deployed
deal** and stores them in a database. So an investor's cash approval to the DVD manager is recorded even when the
investor sent it from its own wallet. (The bond token is not watched: B&D's bond approval is sent by the backend
itself, in the mint API.) A newly deployed deal is watched without a restart. `APPROVAL_LISTENER_EXTRA_CONTRACTS` adds more ERC-20 contracts.

How it listens (`bondpoc.events.ApprovalListener`), chosen with `APPROVAL_LISTENER_STRATEGY`:
- `polling` (default): every `APPROVAL_LISTENER_POLL_INTERVAL_MS` (default 12 s) `eth_getLogs` is read from the block
  after the last processed block up to the chain head, in batches of `APPROVAL_LISTENER_BATCH_SIZE` blocks.
- `websocket` (needs `EVM_WS_URL`): an `eth_subscribe("logs")` push subscription for the watched contracts. If the
  connection drops it reconnects with exponential backoff (1 s, 2 s, 4 s ... at most 60 s), and after every successful
  (re)connect an RPC catch-up fills the gap since the last processed block. Without `EVM_WS_URL` it polls instead.

Both share one block checkpoint (table `sync_checkpoint`), so a restart continues where it stopped, and one store: an
event received more than once (push + gap-fill, overlapping batches) is stored once (unique transaction hash + log
index). RPC calls are retried with backoff (5 attempts, 0.5 s doubling to 10 s). `eth_getLogs` and the decoding of the
logs into typed events use the generic generated `ERC20` wrapper.

Every poll interval the listener also checks the watched contracts: if a new deal was deployed, its contracts are
scanned from `new-contract-lookback-blocks` (default 1000) before the last processed block (re-reading a block is
harmless; not from the newest stored event, which can be older than what public nodes still serve) and a WebSocket
subscription is renewed. A log marked removed by the node (chain reorganisation) is stored as `removed` and hidden from
`GET /api/approvals` unless `includeRemoved=true`; note that `eth_getLogs` polling and WebSocket pushes do not report
removed logs, so a reorganisation of the newest blocks is not noticed in those modes.

On the very first run (nothing processed yet) the listener starts at `APPROVAL_LISTENER_START_BLOCK`, or at the current
block if that is not set; older approvals can be loaded with `POST /api/approvals/backfill`
`{"fromBlock": ..., "toBlock": ...}` (at most 100,000 blocks per call, same batches; it does not move the checkpoint).

```
GET /api/approvals?owner=0xInvestor...&spender=0xDvdManager...&page=0&size=20
```
Filters (all optional): `contractAddress`, `owner`, `spender`, `includeRemoved`; newest first, `amount` in raw
token units. The response is `{"content": [...], "page": {"size", "number", "totalElements", "totalPages"}}`.
**Database**: by default an embedded H2 file database in `./data` (git-ignored), so nothing has to be installed. For
Postgres set `DB_URL=jdbc:postgresql://host:5432/db`, `DB_USERNAME`, `DB_PASSWORD`. The schema is created by Flyway
(`src/main/resources/db/migration`) on startup. `APPROVAL_LISTENER_ENABLED=false` turns the listener off (the APIs
still work).

---

## 8. How the code is organised

```
api/       REST controllers (HTTP in / JSON out). No business logic.
service/   What happens, step by step:
             DeploymentService  POST /api/deployments - pre-flight, steps 1-8 and cash funding
             PlatformService    steps 1-6: decide what can be reused, deploy only what is missing
             BondService        POST /api/bonds/mint
             CashApprovalService POST /api/settlements/cash-approval (unsigned investor transaction)
             SettlementService  POST /api/settlements
             CashApprovalStore  which deal and amount each investor's cash approval is for (per chain)
             PlatformStore / StateStore   the JSON files (platform per chain / deals per chain)
             JobService / StepRecorder    runs a deployment in the background and records its steps
model/     Plain data: PlatformContracts (platform addresses; null = still to deploy), Amounts (token / ETH amounts)
events/    The approval event listener: ApprovalListener (WebSocket push or polling, reconnect, checkpoint), ApprovalCatchUp (batched eth_getLogs), RpcLogFetcher (retries), ApprovalStore, ApprovalEvent entity + repository
reconcile/ The hourly factory reconciliation: ReconcileService (scan, platform check, deals), ReconcileScheduler, FactoryEventHandlers (one handler per event), DealImporter, ChainReads, ReconcileStore (runs, findings)
config/    Web3Config: the web3j beans (HttpService with optional proxy, Web3j, admin TransactionManager, gas provider)
chain/     Everything blockchain-specific:
             contracts/         typed web3j contract wrappers (see "Contract wrappers" below)
             Contracts          loads the wrappers for services; turns each call into a TxResult / named error
             SignerTransactionManager  the web3j TransactionManager behind every wrapper: signs via KMS or private key
             ChainAwareGasProvider                        static gas on local chains, dynamic gas on public chains
             ChainClient        JSON-RPC: nonce, gas, send, wait for receipt, retry, consistent reads
             GasEstimator       gas of a deployment before anything is sent (Step 0)
             ArtifactStore / *Signer   bundled bytecode (gas estimates, TREXFactory/TREXGateway), KMS or private-key signing
```

### Contract wrappers
`mvn compile` generates a typed Java class per contract (`bondpoc.chain.contracts.Token`, `DVDTransferManager`, ...)
from the bundled artifacts in `src/main/resources/artifacts/` with the `web3j-maven-plugin`, into
`target/generated-sources/web3j` (not committed). So there are no hand-written function signatures, structs or event
parsing. Services use the wrappers directly:

```java
Token token = contracts.load(Token::load, tokenAddress);
steps.tx(contracts.send("mint", token.mint(to, amount)));   // a transaction, recorded on the step
boolean paused = contracts.call(token.paused());            // a read
TxResult tx = contracts.deploy("Token", Token::deploy);     // tx.contractAddress() is the new contract
```

The `Web3j`, the admin `TransactionManager` and the gas provider are Spring beans (`config/Web3Config`). In VS Code /
IntelliJ, reload the Maven project after the first build so the IDE sees `target/generated-sources/web3j`.

Three wrappers in `src/main/java/bondpoc/chain/contracts/` are written by hand in the same style:
- `TREXFactory` and `TREXGateway`: web3j's code generator (every version up to 6.1.0) crashes on their
  `deployTREXSuite` structs (`ClaimDetails` has a `uint256[][]` field). `deployTREXSuite`'s selector is computed from
  its full signature, because web3j cannot name the type of an empty `uint256[][]`.
- `Ownable`: `owner()` / `transferOwnership()` on any platform contract.

Signing stays custom: web3j's `RawTransactionManager` only signs with a local private key, so
`SignerTransactionManager` signs through AWS KMS (or a private key) and keeps the handling of public RPC nodes in
`ChainClient` (nonces, retries, reads at an up-to-date block).

### Gas
All gas decisions are made in one place, the gas provider bean (`ChainAwareGasProvider`): the gas of every
transaction the backend sends, of the unsigned approval it builds for an investor, and the fees of the Step 0 cost
estimate. `ChainClient` only sends transactions with the gas it is given. The real provider is chosen from the chain
id when it is first needed:

| Chain | Provider | Gas limit | Priority fee (tip) | Max fee |
|---|---|---|---|---|
| local test chain: `app.chain.gas.local-chain-ids` (default 1337 Besu / Ganache, 31337 Hardhat / Anvil) | web3j `StaticEIP1559GasProvider` | `STATIC_GAS_LIMIT` | `GAS_PRIORITY_FEE_GWEI` | `STATIC_MAX_FEE_GWEI` |
| any other (public) chain | web3j `CappedDynamicEIP1559GasProvider` (web3j 6.1+) | `eth_estimateGas` + `GAS_LIMIT_BUFFER_PERCENT` | node's `eth_maxPriorityFeePerGas`, at most `GAS_DYNAMIC_MAX_FEE_GWEI` | 2 x base fee + tip, at most `GAS_DYNAMIC_MAX_FEE_GWEI` |

`GAS_STRATEGY=static` or `dynamic` forces one of them. In both cases the gas limit is capped at the block gas limit
and the max fee is never below the tip. With static gas nothing is estimated, so a transaction that would revert is
sent and reverts on-chain (fine on a local chain); with dynamic gas it is stopped before sending.

### HTTP proxy
Set `RPC_PROXY_HOST` (and `RPC_PROXY_PORT`, optionally `RPC_PROXY_USERNAME` / `RPC_PROXY_PASSWORD`) and every RPC
request goes through that HTTP proxy; `Web3Config` builds web3j's OkHttp client with it. At startup the log shows
`RPC requests go through the HTTP proxy ...`.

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
`src/main/resources/artifacts/`. The next build regenerates the wrappers from them; a changed function signature then
shows up as a compile error in the service that calls it instead of a failed transaction.

### Tests
`mvn test` needs no blockchain:
- `ContractEncodingTest`: the calldata of every call the backend makes, compared with an encoding from the Solidity
  signature strings, and the generated bytecode compared with the bundled artifacts.
- `ContractsFlowTest`: wrapper -> transaction manager -> signed raw transaction against an in-process fake JSON-RPC
  node (`FakeEthNode`): signer, nonces, static vs. dynamic gas by chain id, receipts, events, reverts.
- `Web3ConfigTest`: RPC requests go through the configured HTTP proxy, with and without credentials.
- `BondServiceTest`, `SettlementServiceTest`: service logic with mocked wrappers (Mockito), including the swap that
  reverts (502) and the swap that is not confirmed (504, no cancel).
- `StateStoreTest`, `CashApprovalStoreTest`: deals and approvals per chain id, taking over files from older versions.
- `ReconcileServiceTest`, `ImportedDealGuardTest`: the reconciliation checks and policies against the fake node; an
  imported deal without a price cannot be settled or approved.
- `CashTokenTest`: amounts converted with the cash token's own decimals (0, 6, 18).
- `ApprovalListenerTest`: the approval listener against the fake node (eth_blockNumber / eth_getLogs), storing into an
  in-memory H2 built by the Flyway migrations: catch-up from the start block, new events, restart from the checkpoint,
  a new deal, first run + backfill, reorg, API filters, pushed WebSocket logs (notification handling, reconnect backoff;
  the socket itself is not tested), RPC retries.
