// Deployed with verify_jwt = false (supabase/config.toml): the scheduler has no user JWT, and the
// function checks its own trigger secret before doing anything. See purge.ts.
import { configFrom, handle } from './purge.ts';

const config = configFrom((name) => Deno.env.get(name));

Deno.serve((request) => handle(request, config, fetch));
