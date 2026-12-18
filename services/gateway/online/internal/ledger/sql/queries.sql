-- name: TryAdvisoryLock :one
select pg_try_advisory_lock($1)::boolean as acquired;

-- name: AdvisoryXactLock :exec
select pg_advisory_xact_lock($1);

-- name: AdvisoryUnlock :exec
select pg_advisory_unlock($1);

-- name: CleanupOrphanIdempotencyKeys :exec
delete from idempotency_keys k
where status = 'in_progress'
  and not exists (
      select 1 from attempts a
      where a.request_id = k.request_id
        and a.scope = k.scope
        and a.status <> 'RELEASED'
  );

-- name: ListLostAttempts :many
select scope, request_id, attempt_no
from attempts
where status = 'RESERVED'
  and (owner_id is null or pg_try_advisory_xact_lock_shared(owner_id));

-- name: InsertBudgetIfAbsent :exec
insert into budgets (scope, currency, limit_micros, updated_at, eval_input_hash)
values ($1, $2, $3, now(), nullif(sqlc.arg(eval_input_hash)::text, ''))
on conflict do nothing;

-- name: CheckBudgetMatchesInput :one
select exists(
    select 1 from budgets
    where scope = $1
      and eval_input_hash = $2
      and currency = $3
      and limit_micros = $4
)::boolean as matched;

-- name: GetBalance :one
select currency, limit_micros, reserved_micros, spent_micros
from budgets
where scope = $1;

-- name: GetTraceJSON :one
select (
    (to_jsonb(t) - 'total_cost_micros') || jsonb_build_object(
        'total_cost', total_cost_micros / 1000000.0,
        'attempts', coalesce(
            (
                select jsonb_agg(
                    to_jsonb(a) - 'scope' - 'owner_id' - 'request_id' - 'currency'
                    order by attempt_no
                )
                from attempts a
                where a.request_id = t.request_id
            ),
            '[]'::jsonb
        )
    )
)::jsonb as data
from request_traces t
where t.request_id = $1;

-- name: GetTotals :one
select
    coalesce(sum(settled_micros), 0)::bigint as actual,
    coalesce(sum(overage_micros), 0)::bigint as overage,
    count(*) filter (where status = 'UNKNOWN')::bigint as unknown,
    count(*)::bigint as attempts,
    (
        select coalesce(sum(reserved_micros), 0)::bigint
        from budgets
        where sqlc.narg(scopes)::text[] is null or scope = any(sqlc.narg(scopes)::text[])
    ) as reserved,
    coalesce(extract(epoch from now() - min(created_at) filter (where status = 'UNKNOWN')), 0)::float8 as oldest
from attempts
where sqlc.narg(scopes)::text[] is null or scope = any(sqlc.narg(scopes)::text[]);

-- name: LockBudgetForReserve :one
select (limit_micros - spent_micros - reserved_micros)::bigint as available, currency
from budgets
where scope = $1
for update;

-- name: ClaimIdempotencyKey :execrows
insert into idempotency_keys (scope, idempotency_key, request_id, status, created_at)
values ($1, $2, $3, 'in_progress', now())
on conflict do nothing;

-- name: LockIdempotencyKey :one
select
    k.status,
    k.response_json,
    k.request_id,
    exists(
        select 1 from attempts a
        where a.scope = k.scope
          and a.request_id = k.request_id
          and a.status in ('UNKNOWN', 'SETTLED')
    )::boolean as pending
from idempotency_keys k
where k.scope = $1 and k.idempotency_key = $2
for update;

-- name: InsertAttempt :exec
insert into attempts (
    request_id, attempt_no, scope, provider, model, currency,
    reserved_micros, status, price_version, created_at, updated_at, owner_id
)
values ($1, $2, $3, $4, $5, $6, $7, 'RESERVED', $8, now(), now(), $9);

-- name: AddBudgetReserved :exec
update budgets
set reserved_micros = reserved_micros + $2, updated_at = now()
where scope = $1;

-- name: UpsertRequestTrace :exec
insert into request_traces (
    request_id, session_id, task, route_reason, provider, model,
    prompt_version, status, total_cost_micros, currency, latency_ms, created_at
)
values (
    $1,
    nullif(sqlc.arg(session_id)::text, ''),
    nullif(sqlc.arg(task)::text, ''),
    $2,
    nullif(sqlc.arg(provider)::text, ''),
    nullif(sqlc.arg(model)::text, ''),
    nullif(sqlc.arg(prompt_version)::text, ''),
    $3, $4, $5, $6, now()
)
on conflict (request_id) do update set
    provider = excluded.provider,
    model = excluded.model,
    route_reason = excluded.route_reason,
    status = excluded.status,
    total_cost_micros = excluded.total_cost_micros,
    latency_ms = excluded.latency_ms;

-- name: LockBudgetForFinish :exec
select 1 from budgets where scope = $1 for update;

-- name: LockAttemptForFinish :one
select status, reserved_micros
from attempts
where request_id = $1 and attempt_no = $2 and scope = $3
for update;

-- name: SettleBudget :exec
update budgets
set reserved_micros = reserved_micros - $2,
    spent_micros = spent_micros + $3,
    updated_at = now()
where scope = $1;

-- name: UpdateAttemptFinish :exec
update attempts
set status = sqlc.arg(status)::text,
    settled_micros = case when sqlc.arg(status)::text = 'SETTLED' then sqlc.arg(settled_micros)::bigint end,
    usage_source = case when sqlc.arg(status)::text = 'SETTLED' then 'provider' end,
    overage_micros = $3,
    updated_at = now()
where request_id = $1 and attempt_no = $2;

-- name: DeleteInProgressIdempotencyKey :exec
delete from idempotency_keys
where scope = $1 and idempotency_key = $2 and request_id = $3 and status = 'in_progress';

-- name: CompleteIdempotencyKey :execrows
update idempotency_keys
set status = 'completed', response_json = sqlc.arg(response_json)::jsonb
where scope = $1
  and idempotency_key = $2
  and request_id = $3
  and status = 'in_progress'
  and sqlc.arg(response_json)::jsonb->>'id' = $3;

-- name: DiscardIdempotencyKey :exec
delete from idempotency_keys k
where k.scope = $1
  and k.idempotency_key = $2
  and k.request_id = $3
  and k.status = 'in_progress'
  and not exists (
      select 1 from attempts a
      where a.request_id = k.request_id and a.status <> 'RELEASED'
  );
