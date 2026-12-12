# Managed LiteLLM accounting

The host's kernel SQLite database stores one row per managed LiteLLM attempt. A gateway request ID is reserved before dispatch. The same ID and payload cannot dispatch again, and a conflicting reuse is rejected. A response settles the reservation before its content reaches the tool loop. The journal stores scope, route, time, outcome, counters, quotas and billing metadata. It stores a request fingerprint without prompts, tool arguments, results or provider credentials.

## Configure a budget

In the current Electron client, open a project and select **Инструменты → Бюджет**. For service-wide usage, open **Настройки → Подключения → Расходы**. The [proposed work overview](design/concept-c/work.md) also shows a project spending summary. It does not replace budget configuration. Set a project policy and a policy for each ordinary run before sending an agent turn. Personal space uses only its project policy. For pairs, choose limits when creating a comparison, then use **Сохранить бюджеты двух запусков** from that comparison's report. The shared project policy still applies. Select **Разрешить работу без лимита** to register an explicitly uncapped scope. A blank or missing policy pauses managed dispatch.

All endpoints below use the authenticated owner kernel API under `/api/v1/kernel/gateway-usage`. Inference-only gateway credentials do not authorize these operations.

| Method and path | Purpose |
| --- | --- |
| `GET /budget?projectId=…&runId=…` | Read policy and remaining budget. Omit `runId` for a project. HTTP 204 means the scope has no policy. |
| `PUT /budget` | Register `{projectId, runId, expectedVersion, tokenLimit, moneyLimit, callLimit?}`. Use version `0` for initial registration and the version returned by the existing policy for edits. Null limit fields make that resource uncapped. Omit `callLimit` on an edit to preserve its previous value. Send an explicit `null` to clear it. |
| `GET /comparison-budget?projectId=…&runId=…` | Read registered pair scope, hard call cap and conservative attempts used. |
| `PUT /comparison-budget` | Register the immutable pair selected by `{projectId, runId}` so the same policy covers both sides and their shared total. |
| `PUT /route` | Register a dated `{connectionId, model, effectiveFrom, maxInputTokens, tariff}`. `maxInputTokens` is a verified upper bound for the configured provider route. |
| `GET /calls` | Read the attempt journal. Filter by `projectId`, `runId`, `connectionId`, `from`, and `until`. Set `limit` to 1–1,000. |
| `PUT /calls/{requestId}/usage` | Supply missing input, cached-input or output counters from an identified provider report. Established counters and original outcomes are preserved. |
| `PUT /calls/{requestId}/billing` | Attach actual billing evidence `{currency, amountMicros, source, kind:"billed"}` to an existing attempt. An identical delivery is idempotent. |

`moneyLimit` contains `currency` and `amountMicros`. The nullable `tariff` contains `currency`, `input`, `cachedInput`, `output`, and `source`. Tariff numbers are integer currency millionths per million tokens. For example, USD 2 per million uncached input tokens is `input: 2000000`. Record the applicable provider price and source for each route. A subscription with no established amount can leave its tariff empty. The dated rate is selected when the request is admitted and is preserved on the journal entry. An estimate from rates and measured counters is distinct from reconciled provider billing.

Each capped call reserves a pessimistic amount for the route's verified input limit and the turn's requested output cap. Admission checks project and run limits, plus the paired-run limit if registered, in one SQLite write transaction. Missing bounds, missing required prices, or unresolved consumption prevent scheduling against the affected cap. After a lost connection or service restart, a potentially sent request remains `outcome_unknown`. The operator can reconcile a billed amount when evidence becomes available. Token usage stays unknown until measured. Supply later authoritative counters through the usage endpoint to resume a capped scope. Increasing the cap does not turn unknown usage into zero. Requests with no applicable cap can still produce measured or unknown accounting records.

A run's optional `callLimit` counts provider requests. Omit it on an edit to preserve the saved limit, send `null` to clear it, or send a nonnegative integer to set it. Read the remaining slots in `remaining.calls`. Pending reservations and potentially sent requests consume a slot. A confirmed `not_sent` releases it. Admission and reservation share one transaction.

## Read usage

The existing `/api/v1/kernel/observability/summary` endpoint joins managed records with kernel traces by request ID. It uses the managed journal for managed calls and keeps compatibility with the optional external usage report for other gateways. Query without a time filter for totals since accounting began. Money is grouped by currency and source. Prompt cache percentages are measured from normalized LiteLLM counters and are weighted by measured input. Reported zero is preserved. Provider quotas are shared by connection and retain an explicitly supplied window and reset where available. Dates, missing values and estimates keep their original meaning in the journal and dashboard.

The gateway reads cached input from normalized LiteLLM `usage.prompt_tokens_details.cached_tokens`. The calculated cost header alone is not evidence of provider billing. [LiteLLM token telemetry](https://docs.litellm.ai/docs/proxy/prometheus) · [LiteLLM spend tracking](https://docs.litellm.ai/docs/proxy/cost_tracking)

Use `HARNESS_COMPARISON_MAX_CALLS_PER_SIDE` in a dedicated benchmark profile to allow one registered pair with a hard maximum number of attempts for each side. Other calls are refused while this mode is active. Both sides together may use at most twice that number. The default `0` leaves the additional call cap unset. Serialized reservations and potentially sent requests count against this limit, and confirmed pre-dispatch cancellations do not. A registered cap remains in force after restart.

The managed router and Java client disable automatic retries. [LiteLLM retry and fallback behavior](https://docs.litellm.ai/docs/router/learn/reliability)
