# Transfer relay

Cloudflare Worker behind the Internet lane. It passes encrypted requests from
the phone to the PC and stores nothing. `DAILY_CALLS` caps the calls per day
(one call carries up to 8 MB) so it cannot use up the account's shared quota.

    npx wrangler dev      # local
    npx wrangler deploy   # live
