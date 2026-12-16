-- 모노드피 초대장 시스템
-- Supabase SQL Editor에서 한 번 실행하세요.
--
-- 흐름:
--   1. 로그인한 사용자가 create_invite()로 초대 코드를 만든다.
--   2. 초대받은 사람이 가입/로그인 후 redeem_invite(code)를 호출한다.
--   3. 코드 검증·사용 횟수 증가는 security definer RPC 안에서만 일어난다.
--      클라이언트는 테이블을 직접 수정할 수 없다.

create extension if not exists pgcrypto;

create table if not exists public.invites (
    id          uuid primary key default gen_random_uuid(),
    code        text not null unique,
    created_by  uuid not null references auth.users (id) on delete cascade,
    max_uses    int  not null default 1 check (max_uses between 1 and 100),
    uses        int  not null default 0 check (uses >= 0),
    expires_at  timestamptz not null default (now() + interval '7 days'),
    created_at  timestamptz not null default now()
);

create table if not exists public.invite_redemptions (
    id         uuid primary key default gen_random_uuid(),
    invite_id  uuid not null references public.invites (id) on delete cascade,
    user_id    uuid not null references auth.users (id) on delete cascade,
    created_at timestamptz not null default now(),
    unique (invite_id, user_id)
);

alter table public.invites enable row level security;
alter table public.invite_redemptions enable row level security;

-- 본인이 만든 초대장만 조회 가능. insert/update/delete는 RPC 전용이라 정책 없음.
drop policy if exists "invites_select_own" on public.invites;
create policy "invites_select_own"
    on public.invites for select
    to authenticated
    using (created_by = auth.uid());

-- 본인의 사용 기록만 조회 가능.
drop policy if exists "invite_redemptions_select_own" on public.invite_redemptions;
create policy "invite_redemptions_select_own"
    on public.invite_redemptions for select
    to authenticated
    using (user_id = auth.uid());

-- 초대 코드 생성: 헷갈리는 문자(0/O, 1/I/L)를 뺀 8자리 코드.
create or replace function public.create_invite(
    p_max_uses int default 1,
    p_expires_days int default 7
)
returns jsonb
language plpgsql
security definer
set search_path = public
as $$
declare
    v_uid uuid := auth.uid();
    v_code text;
    v_row public.invites%rowtype;
    v_alphabet constant text := 'ABCDEFGHJKMNPQRSTUVWXYZ23456789';
    i int;
begin
    if v_uid is null then
        return jsonb_build_object('ok', false, 'reason', 'not_authenticated');
    end if;
    if p_max_uses < 1 or p_max_uses > 100 then
        return jsonb_build_object('ok', false, 'reason', 'invalid_max_uses');
    end if;

    loop
        v_code := '';
        for i in 1..8 loop
            v_code := v_code || substr(
                v_alphabet,
                1 + floor(random() * length(v_alphabet))::int,
                1
            );
        end loop;
        begin
            insert into public.invites (code, created_by, max_uses, expires_at)
            values (
                v_code,
                v_uid,
                p_max_uses,
                now() + make_interval(days => greatest(p_expires_days, 1))
            )
            returning * into v_row;
            exit;
        exception when unique_violation then
            -- 코드 충돌이면 다시 생성
        end;
    end loop;

    return jsonb_build_object(
        'ok', true,
        'code', v_row.code,
        'max_uses', v_row.max_uses,
        'expires_at', v_row.expires_at
    );
end;
$$;

-- 초대 코드 사용.
-- 반환: { ok: true, invite_id, remaining } 또는 { ok: false, reason }
-- reason: not_authenticated | invalid_code | expired | exhausted | already_redeemed | own_invite
create or replace function public.redeem_invite(p_code text)
returns jsonb
language plpgsql
security definer
set search_path = public
as $$
declare
    v_uid uuid := auth.uid();
    v_invite public.invites%rowtype;
begin
    if v_uid is null then
        return jsonb_build_object('ok', false, 'reason', 'not_authenticated');
    end if;

    select * into v_invite
    from public.invites
    where code = upper(trim(p_code))
    for update;

    if not found then
        return jsonb_build_object('ok', false, 'reason', 'invalid_code');
    end if;
    if v_invite.created_by = v_uid then
        return jsonb_build_object('ok', false, 'reason', 'own_invite');
    end if;
    if v_invite.expires_at < now() then
        return jsonb_build_object('ok', false, 'reason', 'expired');
    end if;
    if v_invite.uses >= v_invite.max_uses then
        return jsonb_build_object('ok', false, 'reason', 'exhausted');
    end if;
    if exists (
        select 1 from public.invite_redemptions
        where invite_id = v_invite.id and user_id = v_uid
    ) then
        return jsonb_build_object('ok', false, 'reason', 'already_redeemed');
    end if;

    insert into public.invite_redemptions (invite_id, user_id)
    values (v_invite.id, v_uid);

    update public.invites
    set uses = uses + 1
    where id = v_invite.id;

    return jsonb_build_object(
        'ok', true,
        'invite_id', v_invite.id,
        'remaining', v_invite.max_uses - v_invite.uses - 1
    );
end;
$$;

revoke all on function public.create_invite(int, int) from public, anon;
revoke all on function public.redeem_invite(text) from public, anon;
grant execute on function public.create_invite(int, int) to authenticated;
grant execute on function public.redeem_invite(text) to authenticated;
