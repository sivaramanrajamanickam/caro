# Switching on shared learning (Supabase + GitHub)

CARO works fully without this; learning then stays on your phone. To share road knowledge between phones:

1. **Create a Supabase project** at supabase.com (free plan). Pick region *Southeast Asia (Singapore)*. Save the database password.
2. In Supabase, open **Project Settings → API** and copy:
   - the **Project URL** → GitHub secret `SUPABASE_URL`
   - the **anon / publishable key** → GitHub secret `SUPABASE_ANON_KEY`
3. Open **Connect** (top bar) → **Session pooler** connection string (works from GitHub's servers), put your database
   password into it → GitHub secret `SUPABASE_DB_URL`. This is the admin connection: it is only used by the nightly job,
   never put into the app.
4. In GitHub: **repo → Settings → Secrets and variables → Actions → New repository secret**, add the three secrets.
5. **Actions → Nightly learning → Run workflow** with "Only create/update the database tables" ticked. This creates all
   tables, security rules and functions.
6. **Actions → Build APK → Run workflow**, install the new APK. Settings → Privacy should show "Shared database: connected".

The nightly job then runs every night at 03:30 Malaysia time. You can check its results in Supabase's table editor:
`model_training_history`, `prediction_evaluations`, `model_versions`, `segment_weights`.
