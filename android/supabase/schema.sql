-- Nookstead Player cloud sync (optional transport)
--
-- Paste this whole file into the Supabase SQL editor of your project and run it
-- once. Then install the app build, open Settings, and enter:
--
--   Server URL   https://<project-ref>.supabase.co
--   Anon key     the "anon public" key from Project Settings -> API
--   Email        an account you created in Authentication -> Users
--   Password     its password
--
-- Row level security means each account can only read and write its own row.

create table if not exists public.libraries (
  user_id uuid primary key references auth.users (id) on delete cascade,
  payload jsonb not null default '{}'::jsonb,
  device text not null default '',
  updated_at timestamptz not null default now()
);

alter table public.libraries enable row level security;

drop policy if exists "libraries select own" on public.libraries;
create policy "libraries select own" on public.libraries
  for select using (auth.uid() = user_id);

-- The client upserts (INSERT ... ON CONFLICT DO UPDATE), which needs both the
-- insert and the update policy.
drop policy if exists "libraries insert own" on public.libraries;
create policy "libraries insert own" on public.libraries
  for insert with check (auth.uid() = user_id);

drop policy if exists "libraries update own" on public.libraries;
create policy "libraries update own" on public.libraries
  for update using (auth.uid() = user_id) with check (auth.uid() = user_id);
