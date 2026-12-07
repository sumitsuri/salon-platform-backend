# Salon Platform / Antrahq — Product & Engineering Context

This document is the **single source of context** for AI assistants and engineers extending the salon platform. It describes what each app surface does, how we build and design, and how changes reach production.

---

## 1. Product overview

**Antrahq** (repo name: *salon-platform*) is a **multi-tenant SaaS** for Indian salon chains: walk-in billing, GST invoices, memberships/packages, branch operations, brand admin analytics, and platform-level tenant/sales tooling.

- **Production API:** `https://api.antrahq.com`
- **Production frontend:** static app on CloudFront/S3 (built with `NEXT_PUBLIC_API_URL=https://api.antrahq.com`)
- **Pilot tenants / branches (demo):** e.g. Mantri Lithos, Mantri Webcity under demo brand tenants

Each **tenant** (brand) has **branches**, **staff**, **catalog**, **customers**, and **bookings**. Data is isolated by `tenantId`; managers are scoped to a single `branchId`.

---

## 2. Repository layout

Local monorepo folder (not one git root):

| Path | Git remote | Deploy trigger |
|------|------------|----------------|
| `salon-platform/backend/` | `github.com/sumitsuri/salon-platform-backend` | Push to `main` → ECR + SSM deploy |
| `salon-platform/frontend/` | `github.com/sumitsuri/salon-platform-frontend` | Push to `main` → S3 + CloudFront |
| `salon-platform/marketing/` | separate marketing repo | own workflow |
| `salon-platform/salon-platform-infra/` | Terraform / nginx / deploy scripts | manual / infra pipeline |

**Always commit and push from the correct sub-repo** (`backend/` or `frontend/`), not the parent folder.

---

## 3. Roles and app routing

After login, home route comes from `getHomeForRole()` in `frontend/src/lib/auth-store.ts`:

| Role | Home | Primary app |
|------|------|-------------|
| `PLATFORM_SUPER_ADMIN` | `/platform/overview` | Platform |
| `SALES_EXECUTIVE` | `/platform/sales` | Platform → Sales |
| `BRAND_ADMIN` | `/admin` | Admin (CEO / brand) |
| `BRANCH_MANAGER`, `SALON_MANAGER` | `/manager` | Manager (branch floor) |

**Admin layout** allows `BRAND_ADMIN` and `PLATFORM_SUPER_ADMIN`. Everyone else is redirected to `/manager`.

### 3.1 Sessions — stay signed in until explicit logout (Oct 2026)

**Rule:** a user stays signed in on a device until they press **Logout**, remove that device from **Settings → Signed-in devices**, or an admin ends the session. No idle timeout, however long the app goes unused. **Exception:** `PLATFORM_SUPER_ADMIN` and `SALES_EXECUTIVE` keep a 20-day sliding idle limit (`app.jwt.refresh-token-expiry-ms`).

**How it works**
- Access token (JWT, 15 min, carries a `sid` claim = the device's session id) + an opaque refresh token. One `refresh_tokens` row **per device**; a row existing = session live (rows are deleted on logout/revoke; `revoked` is unused). `expires_at` is NULL for non-platform users. The frontend refreshes silently (app load, tab visible, back online, every 10 min, and on a 401).
- **Logging in never signs other devices out** (before Oct 2026 `login()` deleted all of the user's tokens, so a second phone/browser or a shared account logged the first one out). Cap: `app.jwt.max-sessions-per-user` (25); beyond it the least-recently-used device is dropped.
- Refresh failures: **401** with code `error.session.revoked` / `error.session.accountDisabled` / `error.refreshToken.expired` means the session really ended (client signs out and shows "You were signed out"). Any other failure (5xx, network, timeout) keeps the user signed in and retries. A retried request that still gets 401 after a *successful* refresh does not sign the user out either.
- **Self-heal:** `refresh()` lifts a leftover `expires_at` on non-platform sessions, which also revives sessions that had lapsed under the old 20-day rule if the browser still holds the token (unless another login/reset had deleted the row). `RefreshTokenSchemaPatch` drops NOT NULL on `expires_at` and clears it for live non-platform sessions (replaces the old `RefreshTokenExpiryPatch`).
- **Explicit logout:** `POST /auth/logout {refreshToken}` (idempotent, no auth) deletes that device's session; the client calls it fire-and-forget from `useAuthStore.logout()` (so every Logout button, and the wrong-portal login bounce, ends the server session too) and then clears local state.
- **Sessions end automatically on:** password reset (`PasswordResetService`), admin password/email/role change or deactivation (`BrandUserManagementService`), staff login change (`StaffAccountService`), employee deactivation (`StaffService.deactivate`), tenant suspension (`PlatformManagementService.deactivateTenant`). `JwtAuthenticationFilter` also ignores tokens of disabled users, so a disabled account stops working immediately, not after ≤15 min.

**Signed-in devices** (`SignedInDevices.tsx`, inside `SettingsSheet`, so every app — employee, manager, admin, platform — has it)
- `GET /account/sessions` (current device flagged via the `sid` claim), `DELETE /account/sessions/{id}`, `POST /account/sessions/revoke-others`. A user can only see or end their own.
- Stored per session at sign-in: User-Agent → browser/OS/device type/label ("Chrome on Windows"; `UserAgentParser`, dependency-free), app (employee/manager/admin→"Platform app"), client IP and location, plus last-seen IP/location (written at most hourly; location re-resolved only when the IP changes).
- **IP:** behind ALB → nginx the real client is the entry `app.auth.trusted-proxy-hops` places from the right of `X-Forwarded-For` (prod = 2, local = 0 → socket address). **Location:** `GeoIpService` calls `app.auth.geo.url` (default `https://ipwho.is/{ip}`), async after commit, 2 s timeout, cached 24 h, never blocks or fails a login; private/loopback IPs show "Local network". `app.auth.geo.enabled=false` turns it off.
- Config: `app.jwt.max-sessions-per-user`, `app.auth.trusted-proxy-hops`, `app.auth.geo.*` (env `AUTH_TRUSTED_PROXY_HOPS`, `AUTH_GEO_ENABLED`, `AUTH_GEO_URL`, `JWT_MAX_SESSIONS_PER_USER`).

**Known issues / limitations**
1. **Privacy:** with geo enabled each sign-in IP is sent to a third-party lookup service (default ipwho.is, free tier, rate/terms limits unverified for commercial scale). For production-grade accuracy and no third party, host the lookup yourself (e.g. MaxMind GeoLite2 behind `app.auth.geo.url`). Location is city-level and wrong for VPN/mobile-carrier IPs.
2. **Browser storage can still be wiped:** the session lives in `localStorage` per origin. Safari clears site data after ~7 days of no use in a normal tab (not in an installed PWA), and "clear site data" removes it anywhere. Installed apps ask for persistent storage (`navigator.storage.persist()`); an IndexedDB copy was considered and rejected (evicted on the same schedule). A server-set HttpOnly refresh cookie is the real fix — not built (needs credentialed CORS, SameSite and CSRF handling on `/auth/refresh`).
3. **Refresh tokens are stored in plaintext** in `refresh_tokens.token` (hashing deferred: it would log everyone out if a deploy had to be rolled back). With non-expiring tokens a database leak is now more serious; hash with a lookup-by-hash + legacy fallback as the next hardening step.
4. **A stolen token never expires** until the owner removes the device or an admin ends it. There is no admin "sign out this user everywhere" button (use deactivate / password reset); no new-device alert or email.
5. No refresh-token rotation (deliberate: parallel tabs would race and log people out).
6. Sessions created before Oct 2026 have no device metadata and appear as "Unknown device" until they next sign in. The other 8 locales still show the old "session expired" login banner wording (English/Hindi updated).
7. Local IPv6 loopback shows as `0:0:0:0:0:0:0:1`; real addresses are fine.
8. Old frontend bundles (cached PWAs) treat the new 401 refresh responses exactly like the old 400s, so backend-first deploys are safe.

---

## 4. App surfaces and features

### 4.1 Manager app (`/manager/*`)

**Audience:** Branch managers and salon managers on **tablet/mobile** (bottom tab bar, touch-first).

**Scope:** Single branch (`user.branchId`). APIs must respect branch access; UI assumes one branch context.

| Area | Routes | Capabilities |
|------|--------|--------------|
| **Home** | `/manager` | **Earn-now block first** (Walk-in / Membership / Package promos), then **Today at a Glance**: date selector, **compact monthly target chip** (red &lt;90%, amber 90–99%, green ≥100% of goal; MTD pace + daily avg vs target pace), 2×2 KPI grid, link to Insights |
| **Floor / schedule** | `/manager/schedule` | Floor schedule view |
| **Walk-in** | `/manager/walk-in` | New walk-in, open visits, billing: multi-qty lines, per-unit stylists, services/packages, collapsed membership + **visit scratch card** (when branch enabled), stacked manual + promo/scratch discounts, **full-screen payment success** (amount paid, review QR, Done → home) |
| **Memberships** | `/manager/memberships` | Sell membership (`?sell=1`), **`soldByStaffId` required** |
| **Packages** | `/manager/packages` | Sell service packages on floor; staff seller for package incentive |
| **Customers** | `/manager/customers` | Branch-scoped guest CRM |
| **Bookings** | `/manager/bookings` | Booking list (more menu) |
| **Attendance / employees** | `/manager/attendance` | Team attendance |
| **Stock hub** | `/manager/stock` | Links to inventory + expenditure |
| **Inventory** | `/manager/inventory` | Stock movements |
| **Daily expenditure** | `/manager/expenditure` | **Manager-only daily costs** (misc); not rent/payroll |
| **Services / sales** | `/manager/services` | Service contribution / sales view |
| **Insights** | `/manager/insights` | Recommendations / tips |

**Manager home — business rules (important):**

- **Layout order:** `ManagerHomeFloorActions` (Don’t Let Earnings Walk Away + three promos) **above** `ManagerHomeGlanceSection`; section titles share `manager-home-glance-title` styling.
- **Glance date range:** Default **today**, compare to **previous day**. Selector allows **today**, **this month**, **last month**, or **custom** dates only within **last calendar month → today**.
- **Branch monthly target (manager-visible):** `GET /api/v1/branches/performance/targets` scoped to manager’s branch (same pattern as dashboard). MTD sales through selected date vs **monthlySalesTarget**; API returns **expectedSalesSoFar**, **dailyAverageActual**, **dailyAverageExpected**, **catchUpDailyAverage**, **onTrack**. UI: `ManagerHomeTargetChip` → Insights.
- **Staff promo incentives (constants in `manager-home-sell-incentives.ts`):** Membership **₹50 flat** to credited staff; package **3%** of sale, **cap ₹500**.
- **Expenditure:** Backend sets `managerRecorded=true` only for manager-created **MISCELLANEOUS** lines. List API for managers filters to those rows. Rent, salary, product-cost sync, etc. are **admin-only** (`admin/finance`).

**Mobile nav:** Today | Floor | Stock | Employees | More (FAB walk-in on some screens).

---

### 4.2 Admin app (`/admin/*`)

**Audience:** Brand CEO (`BRAND_ADMIN`) — desktop-first dashboard patterns, multi-branch filters.

| Section | Routes | Capabilities |
|---------|--------|--------------|
| **Overview** | `/admin` | KPI strip, branch performance, employee check-in/sales, targets, P&L/inventory teasers, scope date + branch filters |
| **Intelligence** | `/admin/market-pulse`, `/admin/local-spotlight`, `/admin/insights`, `/admin/guest-voice` | Market and guest intelligence |
| **Operations** | `/admin/bookings`, `/admin/customers`, `/admin/services`, `/admin/inventory`, `/admin/employees` | Full brand operations |
| **Growth** | `/admin/leads`, `/admin/campaigns`, `/admin/whatsapp-templates`, `/admin/promotions`, `/admin/scratch-cards` | Leads, campaigns, promos, **visit scratch campaigns** (prizes, active window) |
| **Business** | `/admin/finance`, `/admin/branches` | **All expenditure categories**, payroll sync, P&L, branch targets, org users; per branch: **monthly sales target**, **Enable scratch-card rewards at walk-in** (`scratchCardEnabled`, default **off**) |

**Expenditure (admin):** Full ledger — rent, employee salary, product cost, accommodation, miscellaneous; payroll sync endpoint; used in finance P&L.

#### 4.2.1 Team requests — leave approvals + salary advances

**Surfaces:** `/admin/requests` (tabs **Approvals · Budget · Deductions**, plus an advance-records panel for edits), 6th tile on the Ops hub (`/admin/ops`, rose accent), pending-requests banner on `/admin/employees`. Employee app: `/employee/advance` (sidebar + "Need a salary advance?" card on Time) and Time → Leave. Shipped Oct 2026.

**Roles**
| Action | Who |
|--------|-----|
| Apply for leave / request advance / cancel own *pending* | Active staff (`StaffAccessService.requireCurrentStaff()`; deactivated staff are blocked) |
| Approve/reject leave (optional note ≤500 chars) | Branch manager (own branch) or brand admin |
| Everything about advances: budget, approve/reject, deductions, per-employee history | **Brand admin only** (`SecurityUtils.assertBrandAdmin()`); managers get 403 |

**Leave workflow:** `PENDING → APPROVED | REJECTED | CANCELLED`. Employee may cancel only while pending. Overlapping leave (pending/approved) is refused. Decisions stamp `decision_note` + `decided_at`; the employee sees the note. Pending list (`GET /leave/pending`) carries each person's approved days this year. Approve/reject bodies are optional so older clients keep working.

**Advance model** (tables `salary_advance_policies` (one row per brand), `salary_advances`, `salary_advance_installments`)
- Policy: pool ₹ (0–10 cr), max pool share per employee % (1–100), max salary multiple (0.1–12×), max installments (1–24), cooldown days (0–365), enabled flag. Defaults on first configure are owner-supplied; until configured employees see "not set up yet".
- **Revolving budget:** `available = pool − Σ SCHEDULED installments`. Approved-but-unrecovered money is "held"; deducted/waived installments free it again. Pending requests do not reserve budget.
- **Employee ceiling** = `min(pool available, share cap − held, salary × multiple − held)`, floored to whole rupees. Employee sees "You can request up to ₹X right now." Blocked reasons: not configured, paused, pending request exists, cooldown (date shown), no headroom.
- **Request:** amount ≥ ₹1, 1–24 installments (also ≤ policy max), reason required (≤500). One open request at a time.
- **Approval:** locks the policy row (`PESSIMISTIC_WRITE`) so concurrent approvals cannot overspend; owner may approve a **lower amount** and/or change installments; rechecks budget and the employee's limits at decision time. Installments split equally, remainder on the last; first deduction defaults to **next month (IST)**. A decided advance cannot be decided again.
- **Repeat flag:** ≥3 requests in the last 180 days (`SalaryAdvanceRules.REPEAT_*`). The owner sees count, total approved, outstanding and pool share for every employee (including those who never asked) via `GET /salary-advances/employees`.
- **Deductions tab:** per month — due, salary, net-after-advances; "Mark month deducted" settles all due installments; single installment deduct or waive. Advance auto-moves to `COMPLETED` when nothing is left to recover.
- **Owner-recorded advances** (`POST /salary-advances/grant`, Budget tab): when cash was handed over outside the app, the owner records staff, amount, installments, first deduction month, reason and note. Same budget and per-employee checks and the same installment schedule as an approval, but no employee request and no cooldown. The advance is flagged `recordedOnBehalf` and the employee app labels it as recorded by the owner.
- **Editing decided advances** (`PUT /salary-advances/{id}`, advance-records panel): the owner can change reason/note, approved amount, installments and first deduction month after a decision (amounts already settled are shown and kept), or set `revoke: true` to waive every remaining scheduled installment and mark the advance cancelled.
- **Pro-rated salary (display only):** `StaffSalaryProRating` = monthly salary × (days present + approved leave days) ÷ calendar days of the month containing the period end (period end is capped via `effectiveEnd` for staff who are no longer active). Shown as a "pro-rated salary" column in the attendance dashboard and the Deductions tab (`proRatedSalary`, `monthlySalary` on the attendance summary); `—` when the staff has no salary set.
- Statuses: `AdvanceStatus` PENDING/APPROVED/REJECTED/CANCELLED/COMPLETED; `InstallmentStatus` SCHEDULED/DEDUCTED/WAIVED.

**API**
- Owner: `GET /salary-advances` (status, staffId, branchId, excludePending, page, size) · `GET /budget` · `PUT /policy` · `GET /employees` (**paginated**: branchId, onlyAsked, search, page, size) · `POST /grant` · `PUT /{id}` (edit/revoke) · `POST /{id}/approve|reject` · `GET /deductions?month=` · `POST /deductions/deduct-month?month=` · `POST /installments/{id}/deduct|waive`.
- Leave: `POST /leave/{id}/approve|reject|cancel` · `GET /leave/pending`.
- Employee (`/staff-portal`): `GET|POST /advances` · `POST /advances/{id}/cancel` · `GET|POST /leaves` · `POST /leaves/{id}/cancel`.

**Code map:** backend `SalaryAdvanceService` (workflow), `SalaryAdvanceRules` (pure money rules, unit-tested in `SalaryAdvanceRulesTest`), `StaffSalaryProRating` (`StaffSalaryProRatingTest`), `AttendanceAnalyticsService` (pro-rated column), `SalaryAdvanceController`, `LeaveService`, `StaffPortalService/Controller`, `SalaryAdvanceSchemaPatch`. Frontend `components/admin/requests/*` (`use-team-requests.ts` holds react-query keys; `AdvanceRecordsPanel.tsx` edit/revoke; `BudgetPanel.tsx` policy + record-advance), `components/AttendanceDashboardSection.tsx` (pro-rated column), `components/employee/StaffAdvanceSection.tsx`, `StaffLeavesSection.tsx`, i18n under `admin.requests` / employee advance keys in `messages/en-IN.json` + `hi-IN.json`.

**Schema:** new tables via `ddl-auto: update`. `SalaryAdvanceSchemaPatch` (idempotent, `@Order(0)`) adds `leave_records.decision_note`/`decided_at` and recreates `leave_records_status_check` to include `CANCELLED`.

**Local testing of the employee app:** `/employee/*` redirects off plain `localhost`. Restart with session-only env — `APP_CORS_ALLOWED_ORIGINS=<defaults>,http://employee.localhost:3000 NEXT_PUBLIC_API_URL=http://127.1:8080 NEXT_PUBLIC_EMPLOYEE_HOST=employee.localhost NEXT_PUBLIC_EMPLOYEE_APP_URL=http://employee.localhost:3000 bash scripts/dev-server.sh restart` — browse `http://employee.localhost:3000/employee/`, then restart without those vars. Seed demo staff logins are in §9.

**Known issues / limitations**
1. **Enum CHECK constraints are not migrated by Hibernate.** Adding any enum value (as `LeaveStatus.CANCELLED` did) fails at runtime with a `*_status_check` violation unless a schema patch recreates the constraint. Recommended fix: Flyway migrations + `ddl-auto: validate` in prod, plus a Testcontainers test that exercises every enum value. Until then: add an idempotent patch for every enum/column change and put it on the pre-deploy checklist.
2. **Advances are not wired into payroll or P&L.** "After advance" in the UI is salary minus installments due; "Mark month deducted" is a manual owner action and does not touch the expenditure/payroll sync. Pro-rated salary is an MTD *display* figure only: it uses a calendar-month denominator, so weekly offs and holidays are not modelled (an employee with a weekly off cannot reach 100%), and it is not fed into payroll sync/expenditure.
3. **No notifications.** Employees and owners are not pushed/WhatsApped on request or decision; they see state in-app (banner, tiles, history) only.
4. **Owner-only advances, not branch-scoped.** Managers cannot see or decide advances; the pool is brand-wide, not per branch.
5. **Deactivated staff:** they cannot request, and are hidden from the per-employee list unless they have history, but their outstanding installments are not auto-waived or accelerated — the owner must settle/waive them manually.
6. **Copy:** English base + Hindi for employee-facing strings; the other 8 locales fall back to English (admin screens are English-only).
7. **Pending requests don't reserve budget**, so several employees can have pending requests that together exceed the pool; the approval-time recheck is what protects the budget.
8. **Employee app on tablet width** renders as a left-aligned mobile column (pre-existing layout behaviour, not specific to this feature).
9. Lint baseline: `src/lib/api.ts` (empty `UpdateServicePackagePlanRequest` interface) and `admin/employees/page.tsx` (`set-state-in-effect`) have pre-existing ESLint errors unrelated to this feature.
10. **Edit history is thin:** every action writes an audit-log row (`ADVANCE_REQUESTED/APPROVED/REJECTED/GRANTED/UPDATED/REVOKED/CANCELLED`, installment deduct/waive, `ADVANCE_POLICY_UPDATED`), but `ADVANCE_UPDATED`/`ADVANCE_REVOKED` carry no before/after values. Revoke is only allowed on an active (approved, not completed) advance.
11. Local demo data was affected once during development (72 seeded demo leaves deleted locally; prod untouched). Re-seed local DB if the leave demo list looks short.

#### 4.2.3 Busy hours — when customers arrive vs who is on the floor (Admin → Intelligence → Busy hours, `/admin/busy-hours`)

Answers the owner question "should staff shifts follow demand instead of a fixed 10-8?" Brand admin only (`assertBrandAdmin`). Added Oct 2026.

**What the owner sees**
- **Action board (the main screen),** built from the platform's own widgets (`DashboardOverviewShell`, `CompactStatsStrip`, `Callout`, `PanelShell variant="dashboard"`): a KPI strip (branches needing action, idle staff cost, where to start), one callout sentence ("N of M branches need action — start with X: <action>"), then one row per branch, most urgent first: status chip (Act now / Small tweaks / On track / Need more data), a compact **bar strip of a typical day** (red = not enough people, blue = people to spare, grey = about right) and the single **Do this** action (`DemandRecommendation.action`). A row expands to the top 3 actions and **Customers by hour**, with a "Full analysis →" link. Period presets 4 weeks / 3 months / 6 months / 12 months; one request returns every branch.
- **Customers by hour** (`CustomersByHour`, shared by the board and the full analysis): day chips (All / Weekdays / Weekends / each day) and a **Bars / Pie / Table** toggle. *Bars*: one column per opening hour with its **whole-number customer count over the period** on top (hover shows "N customers in this period, about M a day", team on the floor, busy %), an orange line for what the team can comfortably serve on the same axis, and a ▲ ✓ ▼ chip per hour. *Pie*: two donuts, customers and team hours by morning / afternoon / evening, for a first-level mismatch read. Columns are fixed-size HTML (`ColumnChart`, `DonutChart`), never a stretched SVG, so nothing distorts on wide or narrow screens; hours outside opening time are left out of the chart and noted underneath.
- **Full analysis (secondary, per branch):** hero figure "team busy X% of the time" with a spare / about-right / stretched gauge; tiles (customers a day + trend vs previous 4 weeks, busiest hour, % of customers served with the right team, idle staff time); **What to do** (recommendation cards: what we see / what to do / why it matters, day + hour chips, "Show on map" highlights the cells); **week map** (weekday × hour heatmap with lenses Customers / Billing / Staffing check, table view, tooltip + keyboard focus); **typical day** chart (customers arriving per hour as bars and "customers your team on the floor can comfortably serve" as a line on the *same* axis — no dual axis — plus a ▲ ✓ ▼ staffing ribbon; day chips All / Weekdays / Weekends / each day; table view); week-shape and year-shape bar charts; "How to read this page".
- Colours: one-hue blue ramp for magnitude; red ← grey → blue diverging scale for staffing; series colours are slots 1-2 of the validated data-viz palette (CSS variables `--bv-*` in `globals.css`, re-stepped for dark mode). Mobile draws the charts at phone width and drops the per-day totals column so the whole day fits.

**Definitions** (also in the "How to read" panel and the page footnote)
- *Arrival*: walk-in = booking `created_at`; ONLINE with a scheduled time = `scheduled_start_at`. DRAFT and cancelled bookings are not visits (cancellations counted separately). Everything bucketed in `Asia/Kolkata`. Revenue = non-voided invoice total of the booking.
- *Staff on the floor*: attendance records split across hours (`DemandInsightsService.addPresence`); a missing exit is taken as closing time or 8 h (cap 14 h). A branch needs ≥20 records over ≥7 days in the period, else staffing views are hidden ("needs attendance").
- *Visit length*: median recorded `actual_duration_minutes` of completed bookings (10-240 min, ≥30 of them), else the average catalogue `estimated_duration_minutes`, else an assumed 45 min; the source is shown.
- *Busy %* (utilisation) = arrivals per hour × visit length ÷ staff on the floor. **Stretched** ≥ 85%; **spare** ≤ 45% *and* at least one person could be freed at the 70% comfort target; otherwise about right. Without attendance the model falls back to each hour vs the branch's own average demand.
- *Days averaged* only from the branch's first customer, per weekday occurrence. Months: last 12 (current one flagged partial); seasonal advice needs ≥ 6 full months.

**Staff timing = branch timing.** Employees are full-time on fixed shifts, and the branch's own opening/closing time (`Branch.openTime/closeTime`, the same fields attendance check-in/out uses) is the single source of truth for those hours — nothing is hard-coded per branch type (spa branches simply have their own hours). Because the whole team is on the floor for all open hours, the advice never says "start later" or "send people home"; the levers are part-timers or borrowed staff for rushes, leave/weekly-off planning, using quiet hours, offers, and headcount (move people to a branch that is short, or don't backfill leavers).

**Recommendations** (`DemandAnalyzer`, pure and unit-tested; each has a one-line `action` for the board, and customer/staff counts are always whole numbers): OVERSTAFFED (team busy ≤ 45% overall — "Move N people to a busier branch, or don't replace the next leavers"), RUSH ("Cover 5-8 pm on every day with N part-timers or borrowed staff, and no leave then", sized to bring that hour to ~70% busy, with the ₹ billed through those hours), QUIET ("Use 10 am-1 pm on weekdays for training and prep, or offer 20% off to fill it", with a scenario estimate and spare staff cost), PREMIUM_HOURS (higher-ticket hours), DAY_MIX (weekly offs on slow days), SEASON, CANCELLATIONS, OFF_HOURS (visits logged outside opening hours — also a data-quality flag), EDGE_HOUR, TREND. Same pattern on several weekdays is merged ("Tue-Thu 2-4 pm"); max 7 per branch (3 RUSH, 3 QUIET, 2 of each other kind), ranked by weight → HIGH / MEDIUM / LOW. ₹ figures marked *estimate*: idle cost = spare staff-hours × average branch salary ÷ (26 × 9 h) × 52/12; promo scenario = 20% off filling half the gap to 70% of an average hour at the branch's revenue per visit.

**Code:** backend `controller/DemandInsightsController` (`GET /api/v1/analytics/demand?startDate&endDate&branchId`, default last 90 days, max 400), `service/DemandInsightsService` (SQL aggregates + attendance), `demand/DemandAnalyzer`, `demand/TimeLabels`, `dto/demand/*` (cells carry `state` + `busyPercent` so the UI never re-derives thresholds); frontend `app/admin/busy-hours/page.tsx`, `components/admin/busy/*` (`BusyHours`, `BranchCard`, `BranchDetail`, `WeekMap`, `DayShape`, `BarChart`, `Recommendations`, `busy-model.ts`, `ChartTooltip`), i18n `admin.busyHours` (English only), nav under Intelligence. No schema changes.

**Known issues / limitations**
1. **Attendance counts everyone who clocks in** (reception, managers included), so utilisation is understated and "idle staff" can be overstated for service staff; the OVERSTAFFED card says so. Roster data does not exist in the product, so shift advice is inferred from who actually checked in, not from planned shifts.
2. **One person per visit**: parallel or multi-stylist services, skills and breaks are not modelled; peaks *within* an hour and festival/holiday effects are not.
3. **Arrival time quality**: if walk-ins are registered late (or the device clock is wrong) the pattern shifts; OFF_HOURS flags the obvious cases.
4. **Performance**: every call scans the tenant's bookings several times (~1 s for 5 branches × 12 months on ~43k bookings locally, no caching). Fine for now; a nightly hourly rollup is the next step for very large tenants.
5. **Seeded demo data** has about 5 people on the floor for ~2 customers an hour, so demo branches look heavily over-staffed (team busy ~30%) — an artefact of the seed, not of the logic.
6. Brand admin only (managers cannot see it); IST is hard-coded; English-only admin copy; no export/print or what-if shift planner yet; inactive branches are excluded from the all-branches view.
7. Local check: log in as the demo brand owner (`aura@antrahq.com`) after giving it a known local password; the other seed brands have too little history for advice.

---

#### 4.2.4 Ask Antra — owner chat assistant (Admin → Intelligence → Ask Antra, `/admin/assistant`)

Owners ask about sales, staff, busy hours, stock and profit in plain words; the answer streams in like a chat app. Plan and market analysis: `backend/docs/AI_COPILOT_PLAN.md`.

- **Principle:** the model is the interface and the reasoner, never the calculator. Every number comes from a read-only **tool** that wraps an existing service (`CopilotToolbox`): `list_branches`, `sales_overview`, `compare_periods`, `service_mix`, `staff_sales`, `attendance_overview`, `busy_hours`, `inventory_overview`, `profit_and_loss`, and `staff_scorecard` (per person: revenue, pro-rated salary, multiple of a salary target (default 4x) and the gap, unique customers, services performed, attendance; all arithmetic in `StaffScorecardService`, revenue and attendance reuse the Staff screens' logic). `attendance_overview` returns a compact per-person summary, not raw punch records. `compare_periods` splits a revenue change into a *visits effect* and a *ticket effect* in code (`PeriodComparison`), so "why did sales drop" is arithmetic, not a guess.
- **Backend** (`com.salonplatform.copilot`): `POST /api/v1/copilot/chat` streams server-sent events (`text`, `tool`, `done`, `error`); `GET /api/v1/copilot/status`. `CopilotService` runs the model-to-tool loop on the request thread so tools see the signed-in user (tenant and branch limits apply exactly as on screens). Brand admin or above only. Guardrails: max 8 tool rounds, 20 messages, 4,000 chars per message, 300 requests per tenant per day (in-memory counter), tool results trimmed to 40k chars (`JsonTrimmer`), 12,000 output tokens per model turn (thinking counts against it; a 2,000 cap used to cut long answers off mid-way), automatic continuation when a turn hits the output limit (up to 3 times, then an SSE `truncated` event so the UI offers Continue), a system prompt that forbids self-calculated numbers and treats tool output as data.
- **Model access** is behind `LlmClient`: `BedrockLlmClient` (Amazon Bedrock Converse API, streaming + tools; credentials from the default AWS chain) or `ScriptedLlmClient` (`provider=fake`, local development and tests only, labels every answer as scripted). The model id is a setting, so models can be compared without code changes.
- **Config** (`app.copilot.*`, all via env): `COPILOT_ENABLED` (default **false**), `COPILOT_PROVIDER` (`bedrock`|`fake`), `COPILOT_MODEL_ID` (default `global.anthropic.claude-sonnet-5-5`), `COPILOT_REGION`, `COPILOT_DAILY_REQUESTS`. Local: `COPILOT_ENABLED=true COPILOT_PROVIDER=fake bash scripts/dev-server.sh restart`.
- **Frontend** (`frontend/src/components/admin/assistant/*`): ChatGPT/Claude-style chat that fills the page (`useFillViewport` sizes it to the visible viewport, so it follows rotation and the on-screen keyboard; the mobile tab bar is hidden on this route) with a full-screen toggle (Esc exits), history sidebar (search, Today/Yesterday/Previous 7 days groups, rename, delete; a drawer below 1024px), message actions (copy, regenerate, edit and resend, Continue on a cut-off answer), collapsible step summary, scroll-to-latest, Enter to send / Shift+Enter newline, Ctrl+Shift+O new chat, `/` focuses the box; history in the browser's localStorage per user (last 50 chats), `Markdown` (safe renderer, tables included, no raw HTML), `streamAssistantChat` in `lib/api.ts` (fetch + SSE with 401 refresh). Conversations are **not** stored on the server yet.
- **Known issues / not yet built:** (1) prod is **off** until Amazon Bedrock model access is granted for the AWS account (Anthropic use-case form, per-model access, quota increase) and the EC2 role gets `bedrock:InvokeModelWithResponseStream`; (2) no check yet that every number in the prose appears in a tool result; (3) tools are read-only, no actions yet; (4) no forecasts, inventory-per-service readiness or autopilot briefs (plan phases 2-4); (5) daily limit is per instance and resets on restart; (6) no token or cost accounting beyond the log line.

- **Service menu, staff service counts and price review (2026-12):** `ServiceInsightsService` + pure `PriceMath` (unit-tested), three read-only Ask Antra tools. `service_catalogue`: services with category, duration, GST and the price at each branch, when prices were last saved, units and sales in a window (default last 3 months), and package plans with contents and saving. `staff_service_counts`: per person the count and price of each service (top 5 plus an "all other services" line so counts add to the total) and, where the person has a monthly target, `unitsPerMonthNeededForTarget` = units per month x target / average monthly service value (assumes today's mix and prices). `price_review`: per branch, gap = branch target - average monthly invoice total over the last N whole calendar months (default 3, ending last month); finds the smallest base rise, spread across services (rounded to Rs 10, Rs 50 above Rs 10,000; capped, default 15%; a little more where priced below the brand median or demand growing, less where demand fell last month), that closes the gap under a **linear customer-reaction assumption** (default 0.5 = a 10% rise loses 5% of units; shown also at 0.3 and 1.2, because the data holds no price changes to measure it from). Package-redeemed lines, variable-price services and services under 1 a month are left alone. Extra sales are converted to invoice terms (branch invoice total / list value of its service lines). It recommends only: no tool changes a price.
- **Workforce, targets and business tools (2026-12):** added after an RCA showed owners' questions failed because each tool only wrapped one screen's totals (see `copilot/insights/*`). All arithmetic is in code and unit-tested (`ShiftMath`, `ImpactMath`, `PlanMath`).
  - `staff_attendance_pay` (`WorkforceInsightsService.attendanceAndPay`): per person days present, hours, **overtime and less time against the branch's opening hours** (same shift definition as the staff app), late minutes, the Attendance screen's pro-rated salary, and an *estimated* payable (hourly rate = salary / days in month / shift hours; overtime and less time priced at it; incident penalties deducted). AntraHQ has no overtime pay policy, so the answer says it is an estimate. Days with a check-in and no check-out are counted and reported, never guessed.
  - `late_arrivals_impact` (`punctualityImpact`): who is late, how often, per month, pattern (CONSISTENT = late on >=20% of days and in >=2/3 of months), and an estimated sales loss from comparing their late days with their on-time days **and with colleagues at the same branch on the same dates** (so quiet days are not blamed on them); shown against their own sales, monthly target, branch and brand sales. Sales here are service value at list price (fast, consistent for comparing days); an association, not proof. No rupee figure under 5 late / 5 on-time days.
  - `target_plan` (`TargetPlanService`): month target for every person, branch and the brand (brand = sum of branch targets) from the targets set on staff and branches: sales so far (staff: net service sales; branch: invoice totals, as on the Targets screens), ahead/behind, needed per day (people: per expected working day from the last 8 weeks' attendance and approved leave), outlook (ON_TRACK / STRETCH / UNLIKELY), projected month end, suggested sales for the next 7 days weighted by each branch's usual weekdays, staff-target-vs-branch-target coverage, incentives, and a day-by-day tracker. **No plan is stored**: the plan is a function of targets, sales so far and attendance, so asking again on any day gives the updated plan and tracker. Reminders/daily digests are not built.
  - `customer_insights` (new vs returning, repeat rate, lapsed groups, top spenders), `bookings_overview` (cancellations, online vs walk-in; there is no no-show status), `memberships_and_packages` (sold, active, expiring, unused credit), `payments_and_discounts` (cash/UPI/card and promo/membership/manual discounts per branch), `offers_performance` (bills, revenue, discount per offer or coupon; campaign messages are not linked to bills), `branch_reputation` (Google rating, reviews, profile completeness) and `leave_and_advances` (pending leave, approved leave taken, salary advances pending and still to recover; advances are owner-only) in `BusinessInsightsService`.
  - **Privacy:** customers reach the model only as first name plus the last four phone digits (`BusinessInsightsService.ref`); no full names or numbers. Not stored, so not answerable: birthdays, no-shows, campaign revenue, product vendor.
  - **Cost:** 22 tools make each question's prompt about 3k tokens larger than before (roughly 10k to 13k); answers that call a tool use two model turns as before.
  - Verify locally with `node scripts/ask-antra.mjs "<question>"` (real model; local only).

#### 4.2.5 AI gateway — guardrails and cost control for Ask Antra (`com.salonplatform.aigateway`)

Every Ask Antra conversation passes through the **AI gateway** before a model is called, and its tool data and answers pass through it too. It is a self-contained module (it imports nothing from the rest of the app; `ModuleIndependenceTest` enforces that) so it can later be extracted into a standalone service used for any AI chat. Full design, extension points and limits: `backend/src/main/java/com/salonplatform/aigateway/README.md`.

- **Topic guard:** Ask Antra answers only about the asking brand's business. Greetings and "who are you" are answered from fixed text for free; general-assistant requests (code, poems, translation, general knowledge, news, recipes, homework) are refused before any model is called; strong business words (sales, branch, staff, customer, GST...) or the brand's own branch and staff names put a question on topic; generic words (offer, product, stock, hair...) need two together or a small-model classifier (`LlmScopeClassifier`, Claude Haiku 5.5, about ₹0.002 per call). Vocabulary: `AskAntraProfile`.
- **Sensitive data:** credentials (API keys, tokens, passwords given in a sentence, private keys, connection strings) and card numbers are **blocked** and the chat removes the message from the browser's saved history; phone numbers, emails, Aadhaar, PAN and bank accounts are **redacted** to `[REDACTED:...]`. Tool results are cleaned on the way to the model, answers on the way back (identifiers such as branch ids are never mistaken for phone numbers). Prompt-injection attempts and forged chat-template tokens in history are refused.
- **Budgets (per business unless stated), all env-configurable:** 60 questions per person per day (`COPILOT_DAILY_REQUESTS_PER_USER`), 300 per business per day, **₹300 per business per day and ₹3,000 per month** of model spend (`COPILOT_DAILY_SPEND_INR`, `COPILOT_MONTHLY_SPEND_INR`, priced from token usage in `AiGatewayConfiguration`, USD to INR 88), and a **30-minute cool-down after 5 refused attempts within an hour** (`COPILOT_VIOLATIONS_BEFORE_COOLDOWN`, `COPILOT_COOLDOWN_MINUTES`). Refused and free answers cost nothing and do not use the question allowance.
- **Audit and visibility:** table `ai_gateway_events` (decision, reason, kinds of data seen, tokens, rupees, latency; never message text; created by `AiGatewaySchemaPatch`). `GET /api/v1/copilot/usage` (owner: allowance used) and `GET /api/v1/platform/ai-gateway/usage?days=30` (platform admin: per business questions, refusals, tokens, spend).
- **Hinglish:** owners can write Hindi in English letters ("pechle mahine ka kitna sales tha?") or Devanagari. The gateway detects it (`LanguageDetector`), understands it (Hinglish vocabulary in `AskAntraProfile`, Hinglish refused intents in `DefaultIntents.HINGLISH_GENERAL`, Hindi-order password and injection rules) and answers its own messages in Hinglish (`AskAntraProfile.hinglish()`); the model is told to answer in the owner's language and script, in the masculine, keeping business terms in English. Classifier prompt is language-aware. Empty-state tip in the chat UI. Other Indian languages in Latin letters are answered by the model in kind but the gateway's own messages stay English.
- **Frontend:** a refusal arrives as an ordinary assistant message (SSE `text` then `blocked`); a blocked secret is replaced by "Message removed..." in the saved chat; the SSE `replace` event swaps an answer the gateway redacted.
- **Known issues / not yet built:** detection is rule-based (no names or addresses in free text, unknown secret formats missed); padding a general question with business words can still reach the model (system prompt, spend caps and cool-down are the backstops); two simultaneous requests can both pass just under a cap; no retention job for the audit table; no platform screen for the usage API; vocabulary is English and Hinglish only; the classifier fails open for a single weak word.

#### 4.2.7 Voice input for Ask Antra ("speak instead of typing")

Many salon owners and staff speak better than they write. The Ask Antra message box has a microphone, a language picker (English/Hinglish, Hindi, Marathi, Gujarati, Punjabi, Bengali, Tamil, Telugu, Kannada, Malayalam, starting from the app's own language and remembered per device) and a "Send when I stop speaking" switch (on by default). Frontend only: `frontend/src/components/admin/assistant/{useSpeechInput.ts,voice.ts,Composer.tsx}`.

- **How it works (tier 1, shipped):** the browser's built-in speech recognition (Web Speech API; Google's service in Chrome/Android, Apple's in Safari/iOS) turns speech into text in the message box, live. **Antra's servers never receive audio**: only the text, which then passes through the same AI gateway as typed text (secrets blocked, personal data redacted, topic and budget checks, Hinglish/Devanagari handling). Replies come back in the language and script spoken (Hindi in Devanagari, Telugu in Telugu, and so on). **Cost to us: ₹0, no new vendor, no key, no infrastructure; it scales with the users' devices.** A first-use notice tells people their phone's speech service does the transcription.
- **Where it works:** Chrome and Edge on desktop and Android, Safari 14.5+ on iPhone, Samsung Internet. Not Firefox, and often not in-app browsers (WhatsApp/Instagram links); there the microphone is simply not shown and typing works as before.
- **Why not server-side speech-to-text now (research, Nov 2026):** that is what ChatGPT-style dictation is believed to do (record audio, send to a speech model), and it is the right tier 2 for unsupported browsers and for higher accuracy on mixed Hindi-English speech. It adds a vendor, a key, audio leaving our boundary (DPDP consent and retention terms), and a per-minute cost (published list prices seen: Google Chirp about $0.016/min, Deepgram Nova-3 about $0.008-0.009/min; Sarvam, OpenAI and AWS Transcribe prices were not confirmed). No independent Hindi/Hinglish accuracy ranking exists, so **choose by a bake-off on recorded owner audio** (Sarvam Saaras, OpenAI transcribe, Google Chirp, AWS Transcribe hi-IN) before spending. Design for tier 2: record 10-30 s clips with MediaRecorder, POST to a backend `SpeechToText` SPI (like the gateway SPIs), never store audio, hard size/duration limits, bill the seconds to the gateway ledger, text then follows the normal chat path.
- **Tier 2 (built, OFF by default): server-side speech to text.** Package `com.salonplatform.speech`: SPI `SpeechToText` with `SarvamSpeechToText`, `OpenAiSpeechToText` and a `FakeSpeechToText` (local/tests). Nothing is active unless `SPEECH_ENABLED=true`, `SPEECH_PROVIDER=sarvam|openai` and the matching key (`SARVAM_API_KEY` / `OPENAI_API_KEY`) are all set; otherwise `GET /copilot/status` says `speech.server=false`, the app keeps using the browser recogniser and `POST /copilot/transcribe` answers 503. When on, the microphone records 5-30 s (`useServerSpeech`, MediaRecorder: webm on Android/Chrome, mp4 on iPhone) and uploads to `POST /api/v1/copilot/transcribe`; the text then follows the normal chat path through the gateway. This path also works inside app-store wrappers where the browser API does not. Safeguards: brand admin and licensed brand only, audio type/size/language allow-lists, max 30 s and 1 MB, 900 s per person per day (`SPEECH_DAILY_SECONDS_PER_USER`), refused when the business has used its daily or monthly assistant spend; every call is a `SPEECH` row in `ai_gateway_events` (seconds in `input_chars`, rupees in `cost_inr`, so it counts towards the business's spend limit); audio is never stored or logged; provider error bodies are never shown. First-use notice changes to say the recording is sent to a speech service and discarded. **To enable later:** run the bake-off on recorded owner audio, set the three env vars on the app host through the infra repo (Terraform/SSM), restart; feedback below shows which engine does better. Request shapes for Sarvam (`api-subscription-key`, `language_code`, `transcript`) and OpenAI (`Bearer`, `language`, `text`) are covered by tests against a local fake server; **they have not been called with real keys yet**, so confirm audio formats (webm/mp4) with one real call before enabling.
- **Quality feedback (live with this change):** under every answer a thumbs up / thumbs down (down asks why: numbers wrong, wrong language, did not answer, too long, too slow, other). When the question was spoken, also "Did Antra hear you correctly? Yes / No". `POST /api/v1/copilot/feedback` upserts one row per (user, answer) in `assistant_feedback`: rating, reason codes, typed or voice, speech engine (`browser`, `sarvam`, `openai`), language and heard-correctly. **No question or answer text is stored.** Platform admin reads `GET /api/v1/platform/ai-gateway/feedback?days=30`: counts by input mode / engine / language, per day, and thumbs-down reasons. Speech accuracy per engine = heardRight / speechChecked; compare engines and languages before changing the default. There is no screen for this yet (API only).
- **Known limits:** recognition quality is the browser vendor's and is unverified on real phones for Indian languages (only simulated in tests); Roman-letter Hinglish is best-effort under "English / Hinglish"; Devanagari replies are returned when speaking Hindi; no text-to-speech (reading answers aloud) yet; one utterance at a time (stops when the person pauses).

#### 4.2.6 Sales forecast and stock readiness (Admin → Intelligence → Sales forecast, `/admin/forecast`; package `com.salonplatform.forecast`)

Expected sales for the brand and each branch, with festival and seasonal effects, plus a check that each branch has enough product for the services it is about to do. **Trained per brand on that brand's own invoices; nothing leaves the database.**

- **Data:** invoiced totals (`invoices.grand_total`, `deleted_at IS NULL`) per branch per day in India time, from each branch's first sale up to yesterday (or the last day with data; `stale` is flagged after 3 days without). Brand forecast = sum of branch forecasts.
- **Model (`ForecastEngine`):** per branch, four candidates are fitted (weekday profile; trend + weekday + start/end of month; + festivals; + month-of-year) by weighted ridge regression on log revenue (`GamTrainer`, `Ridge`), recent days weigh more (half-life 150 days), trend is damped and clamped, closed weekdays and festival closures are forecast as zero. **`Backtest`** (rolling origin, 8 origins every 14 days, 30-day horizon) scores each on days it never saw; the simplest model within 3% of the best wins. Confidence = typical error on 30-day totals (HIGH ≤ 8%, MEDIUM ≤ 15%). The likely range is the empirical P10–P90 of actual/predicted in the backtest. Needs ≥ 28 days of sales (profile model, LOW confidence, until ~4 months).
- **Festivals (`FestivalCalendar`, `resources/forecast/festival-dates.csv`):** 22 festivals/occasions with a run-up, main day and aftermath, dates 2024–2027 (**extend the CSV every year**; the API returns `calendarEnds`). Each phase starts from a modest assumption (`app.forecast.festival-prior-weight`, default 0.5 of the built-in prior) and is corrected by the brand's own history; a festival the brand has not lived through keeps only the scaled assumption and is labelled so in the UI. Priors are product assumptions, not measured: revisit once several brands have a year of history.
- **Stock readiness (`StockReadinessService`, `UsageModel`):** the app has no service-to-product recipe, so usage per service is learned: weekly `USAGE`/`WASTAGE`/`RETAIL_SALE` movements of each product against weekly services done per category (non-negative least squares, or one average rate if that predicts held-out weeks better). Applied to already-booked services (`CONFIRMED`/`IN_PROGRESS`) plus the walk-ins the sales forecast expects (forecast revenue ÷ revenue per service), compared with `branch_inventory`. Products with no usage history are only checked against their reorder level.
- **API:** `GET /api/v1/forecast/sales?days=7..90` and `GET /api/v1/forecast/stock-readiness?days=1..30` (brand admin: all; branch manager: own branch). Assistant tools `sales_forecast` and `stock_readiness`.
- **Jobs:** `ForecastWarmupJob` retrains every active brand nightly (04:30 IST) and 45 s after start-up, and logs per-brand and per-branch accuracy (`Sales forecast trained: ...`). Results are cached 2 h per brand.
- **Known limits:** no persisted forecast-vs-actual history yet (accuracy comes from backtests); no regional festival calendar (pan-India dates; regional ones are learned from data only); wedding-season dates are not modelled beyond month-of-year; one outlier day can still move a small branch; stock check assumes usage is logged in `inventory_movements`; manager UI not built (API allows it); branch targets (`monthlySalesTarget`) are compared when set.

### 4.3 Platform app (`/platform/*`)

**Audience:** Antrahq internal — `PLATFORM_SUPER_ADMIN` or `SALES_EXECUTIVE`.

| Role | Features |
|------|----------|
| **Platform super admin** | `/platform/overview`, `/platform` tenant list, **`/platform/usage`** (customer usage), `/platform/sales/*` pipeline, incoming leads, sales team |
| **Sales executive** | `/platform/sales` pipeline, `/platform/sales/growth`, lead detail; restricted from tenant admin routes |

Backend: `/api/v1/platform/*` for tenants, users, cross-tenant operations.

#### 4.3.1 Customer usage (platform analytics)

**Product name in UI:** “Customer usage” — adoption and feature-level activity across **all brands** (tenants), with drill-down to branches and users.

| Surface | Route | Purpose |
|---------|-------|---------|
| Portfolio | `/platform/usage` | KPI cards with change vs previous period, **account health** table (score, status, trend sparkline, change, adoption, last active) with health-segment filter, **feature adoption across brands** (brand reach, last used, trend), platform daily chart, **brand × app heatmap** |
| Brand drill-down | `/platform/usage/detail?tenantId={uuid}` | Tabs: **Overview** (health score + breakdown, KPIs, auto-generated findings, daily events by app), **Features** (events, user reach, trend, first/last used), **Branches** (scorecard incl. silent branches + **feature × branch matrix**), **Users** (events, features, last seen, status + **feature × user matrix**), **Activity** (recent events feed); plus branch × app heatmap and user activity calendar; filters: date, branch, user, role, search |

**Audience:** `PLATFORM_SUPER_ADMIN` only (`SecurityUtils.assertPlatformAdmin()` on APIs).

**Production URLs:** Platform UI `https://platform.antrahq.com/platform/usage/` · API `https://api.antrahq.com`.

---

##### Data model and ingestion

| Store | Role |
|-------|------|
| **`product_events`** | Raw telemetry (source of truth for live analytics). Rows include `tenant_id`, `user_id`, `branch_id`, `role`, `portal`, `event_name`, optional `feature_key`, `route`, `occurred_at`, `session_id`. |
| **`usage_daily_*` rollups** | `usage_daily_tenant`, `usage_daily_tenant_feature`, `usage_daily_user` — populated by `ProductUsageRollupService` (hourly / on portfolio refresh). Used when raw reads fail or for legacy summary paths. |
| **`user_usage_snapshot`** | Login counts, last seen, `days_active_28d` (updated from rollups). |

**How events are produced (frontend):**

- `ProductTelemetryTracker` on employee / manager / admin shells records sign-in, session, screen views, feature use.
- Stable **feature keys** are derived from routes only (brand-agnostic): `frontend/src/lib/product-analytics/route-feature-map.ts` → e.g. `/admin/guest-voice` → `admin.guest_voice`.
- Ingest: `ProductTelemetryIngestService` → `POST /api/v1/telemetry/events` (see `IngestTelemetryEventRequest`).

**Feature dimension in SQL:** `ProductUsageSqlSupport.featureDimensionSql()` probes `information_schema` for `product_events.feature_key`. If the column is missing (older prod DB until patch runs), SQL uses `event_name` only; otherwise `COALESCE(NULLIF(TRIM(feature_key), ''), event_name)`. Call `usageSql.ensureTelemetrySchema()` at the start of portfolio/tenant analytics (via `ProductTelemetrySchemaPatch.ensureProductEventsColumnsPublic()`).

**Do not** reference a non-existent `route` column in analytics GROUP BY (removed from prod-safe paths).

---

##### Backend APIs and services

| Endpoint | Response | Service |
|----------|----------|---------|
| `GET /api/v1/platform/usage/portfolio?from&to&includeDemo&tenantId&branchId` | `PlatformUsagePortfolioResponse` | `PlatformUsageAnalyticsService.portfolio()` |
| `GET /api/v1/platform/usage/tenants/{tenantId}/analytics?from&to&branchId&userId&role&search` | `PlatformUsageAnalyticsResponse` | `tenantAnalytics()` — resilient sections (`safeDailyTenant`, `safeFeatureUsage`, …) |
| `GET /api/v1/platform/usage/heatmap?from&to&includeDemo&tenantId&branchId` | `PlatformUsageHeatmapResponse` | `heatmap()` — portal totals; tenant×portal grid (portfolio); branch×portal + user×day when `tenantId` set |
| `GET /api/v1/platform/usage/insights/portfolio?from&to&includeDemo` | `PlatformUsageInsights.Portfolio` | `PlatformUsageInsightsService.portfolio()` — per-brand totals vs previous period, health, daily trend, platform feature reach |
| `GET /api/v1/platform/usage/insights/tenants/{tenantId}?from&to&branchId` | `PlatformUsageInsights.Tenant` | `PlatformUsageInsightsService.tenant()` — health, daily-by-app, feature/branch/user rows with last-used and trends, feature × branch and feature × user matrices, recent activity |
| `GET /api/v1/platform/usage/summary?from&to&includeDemo` | Legacy rollup-oriented summary | `PlatformUsageService` |
| `GET /api/v1/platform/usage/telemetry-status` | Pipeline health | `ProductTelemetryStatusService` |

**Insights layer (adoption analytics):** `PlatformUsageInsightsService` is deliberately separate from `PlatformUsageAnalyticsService` so the existing screens are untouched. It reads `product_events` directly with explicit SQL strings, compares the selected range with the immediately preceding range of equal length, and collapses daily series into at most 60 buckets for sparklines (`bucketize`). **Health score (0–100)** = 35% adoption (active ÷ provisioned users, capped at 100) + 25% feature breadth (distinct features ÷ core set of up to 8) + 20% stickiness (WAU ÷ MAU) + 20% momentum (events vs previous period, 50 = flat). Status: `DORMANT` (no activity in last 14 days; score capped at 25), `NEW` (no previous-period baseline), `AT_RISK` (score < 45, or events fell ≥ 50% from a previous period with ≥ 20 events; score capped at 44), `WATCH` (45–69), `HEALTHY` (≥ 70). The score components are returned so the UI can explain it. Rules are unit-tested in `PlatformUsageInsightsServiceTest`.

**Core class:** `PlatformUsageAnalyticsService` — filters via inner `EventFilter` / `FilterSql` (`AND tenant_id = ?`, branch, user, role, search, demo exclusion).

**Date ranges:**

- Frontend sends ISO instants from **local calendar bounds** (`toIsoDateTimeRange` in `frontend/src/lib/date-range.ts`) so “Today” / “Last 60 days” match operator timezone (e.g. IST).
- Backend `normalizeRange()` maps request instants to **UTC date** bounds (`InstantRange.fromDates`) for SQL `occurred_at >= ? AND occurred_at < ?`.

**Portfolio logic (high level):** Count raw `product_events` in range; if table ready, build from live events + optional rollup refresh; if aggregates return 0 but raw count &gt; 0, rebuild via resilient path; if table unavailable and no raw rows, fall back to `portfolioFromRollups()`.

---

##### Frontend modules

| File | Responsibility |
|------|----------------|
| `frontend/src/app/platform/usage/page.tsx` | Portfolio entry |
| `frontend/src/app/platform/usage/detail/page.tsx` | Brand drill-down (`tenantId` query) |
| `PlatformUsagePortfolioView.tsx` / `PlatformUsageTenantView.tsx` | Charts (MetricChart), tables, filters |
| `PlatformUsageFilterBar.tsx` | Date, branch, user, role, search |
| `insights/PortfolioInsights.tsx` / `insights/TenantInsights.tsx` | Adoption insights UI (health, change, trends, matrices); replace the former brand/feature/branch/user tables |
| `insights/usage-viz.tsx` / `insights/usage-format.ts` | Shared visuals (health badge/ring, score breakdown, change chip, relative time, stacked daily bars, matrix grid) and status metadata |
| `feature-labels.ts` + `lib/product-analytics/feature-key-labels.ts` | **Display names** for keys (e.g. `admin.guest_voice` → “Guest voice”) — keys stay dotted in DB only |
| `UsageHeatmap.tsx` / `PlatformUsageHeatmapSection.tsx` | Heatmap grids and drill-down (portfolio: click brand cell → detail; tenant: branch cell sets `branchId` in URL) |
| `frontend/src/lib/api.ts` | `getPlatformUsagePortfolio`, `getPlatformUsageAnalytics`, `getPlatformUsageHeatmap` |

**UI rules for feature names:** Tables and charts show **catalog labels**, not raw `admin.home` strings. Optional tooltip (`title`) holds the stable key for support. Subtitle on tenant feature rows may show “Admin app” / “Manager app” via `featurePortalLabel()`.

---

##### Known pitfalls (read before changing usage SQL)

1. **Java text-block concatenation** — Patterns like `""" SELECT """ + expr` or `""" ... """ + sql.whereClause + """ GROUP BY ... """` can compile to invalid SQL (`SELECTCOALESCE`, `?GROUP BY`). **Always** use explicit strings: `"SELECT " + dim + " ..." + sql.whereClause + " GROUP BY ..."`. This caused prod symptoms: header showed correct **totalEvents** / WAU while daily chart, features, and user rows were **empty** (failed queries caught in `safe*` methods).
2. **Partial failure** — Summary queries (`COUNT(*)`, `COUNT(DISTINCT user_id)`) can succeed while breakdown queries fail; UI looks “half broken”. Use verification scripts after changes.
3. **Deploy timing** — Backend EC2 restart may return **502** for ~30–60s; heatmap may 500 until new container is live.
4. **Demo tenants** — Portfolio `includeDemo` checkbox; demo tenant IDs excluded from platform filters when unchecked (`EventFilter.platform`).

---

##### Verification before prod (required for usage work)

Scripts live in monorepo `salon-platform/scripts/` (run from dev machine; not deployed):

```bash
# 1) SQL patterns against local Docker Postgres (feature_key present/absent)
bash salon-platform/scripts/verify-usage-sql-local.sh

# 2) API contract — local or prod
API_BASE=http://localhost:8089 MYSTIC_TENANT_ID=<tenant-with-events> \
  node salon-platform/scripts/verify-tenant-usage.mjs

# Prod (default API https://api.antrahq.com, Mystic tenant id in script)
node salon-platform/scripts/verify-tenant-usage.mjs
```

The script also checks the insights endpoints for internal consistency (trend buckets sum to event counts, per-app split equals the daily total, segments equal brand count, dormant brands score ≤ 25).

**Testing the platform app locally:** `/platform/*` on any host other than the platform host redirects to production. For a local run, start the stack with session-only env vars (do not commit them): `APP_CORS_ALLOWED_ORIGINS=http://localhost:3000,http://platform.localhost:3000 NEXT_PUBLIC_PLATFORM_HOST=platform.localhost NEXT_PUBLIC_PLATFORM_APP_URL=http://platform.localhost:3000 NEXT_PUBLIC_API_URL=http://127.1:8080 bash scripts/dev-server.sh restart`, then open `http://platform.localhost:3000/`. (`127.1` is used because the client drops a `localhost` API URL on non-`localhost` hosts and assumes a same-origin proxy.) The local database has almost no telemetry; generate synthetic events tagged `properties->>'synthetic' = 'true'` and delete them afterwards.

**Pass criteria when `totalEvents > 0`:** `sum(daily.eventCount) > 0`, `featureUsage.length > 0`, `activeUsersInRange > 0` (and ideally user rows with `eventsInRange > 0` when event `user_id`s match `users` table).

**Typical deploy order for usage features:** backend first (`salon-platform-backend` `main`) → wait for GitHub Actions + SSM → run prod verify script → frontend if UI/API types changed → hard refresh platform (CloudFront).

---

##### Key commits (reference)

| Area | Notes |
|------|--------|
| SQL concatenation fix | `PlatformUsageAnalyticsService` + `ProductUsageSqlSupport` — explicit SQL strings |
| Heatmap API | `PlatformUsageHeatmapResponse`, `GET .../usage/heatmap` |
| Labels + heatmap UI | `feature-key-labels.ts`, `PlatformUsageHeatmapSection` |

---

### 4.4 Customer / public routes (same frontend build)

| Route | Purpose |
|-------|---------|
| `/login`, `/forgot-password`, `/reset-password` | Auth |
| `/book/...` | Online booking per tenant/branch slug |
| `/pass` | Customer pass / visit pass flows |
| `/review` | Post-visit review |
| `/scratch` | Guest scratch-card reveal (token in query); public API |

These share the static export; not part of manager/admin shells.

---

### 4.5 Backend API (cross-cutting)

Spring Boot 3.5, Java 21, PostgreSQL, Redis. Key modules (see `backend/README.md`):

- Auth JWT, multi-tenant security (`SecurityUtils`, branch access)
- Bookings, billing, GST invoices (PDF)
- Memberships, packages, promotions
- Analytics: dashboard, staff sales, **staff promo sales**, service contribution, attendance, recommendations
- Branch target performance (`BranchPerformanceService`; **managers** may read targets for their branch only)
- **Scratch footfall:** `/api/v1/scratch-cards/*` (issue, redeem, by-booking), `/api/v1/scratch-campaigns/*` (admin), public scratch endpoints; **one card per bill** (`booking_id` uniqueness)
- Expenditures (with manager vs admin semantics)
- Inventory
- Platform tenant administration
- Sales module (leads) for platform
- **Busy hours:** demand vs staffing insights (`/api/v1/analytics/demand`) — see §4.2.3
- **Team requests:** leave approvals + revolving salary-advance budget (`/api/v1/salary-advances/*`, `/api/v1/leave/*`, `/api/v1/staff-portal/advances|leaves`) — see §4.2.1

**Schema evolution:** Many `*SchemaPatch` `ApplicationRunner` classes apply idempotent SQL (e.g. `ExpenditureSchemaPatch`, `MembershipSoldByStaffSchemaPatch`, `ScratchCampaignSchemaPatch`, `branches.scratch_card_enabled` default false).

**Walk-in billing:** Manual manager discount may **stack** with scratch/coupon promo (`BookingService` / `GstCalculationService`).

---

## 5. Development guidelines

Patterns consistently used in this codebase — **follow these for new work**.

### 5.1 General engineering

- **Minimize diff scope** — fix the requested behavior; do not refactor unrelated code.
- **Match existing conventions** — naming, folder layout, TanStack Query keys, `api.ts` client methods, DTO shapes.
- **No over-abstraction** — prefer inline logic over one-off helpers; reuse existing lib/components.
- **Comments** — only for non-obvious business rules (e.g. manager expenditure vs admin).
- **Tests** — add only when they cover real behavior; run `mvn test` (backend) and `npm run build -- --webpack` (frontend) before prod deploy.
- **Commits** — only when explicitly requested; never force-push `main`; never commit secrets (`.env.local`, credentials).

### 5.2 Frontend

- **Next.js App Router**, static export for production (`output: export` pattern; build via `npm run build -- --webpack`).
- **TypeScript** strict; types for API in `frontend/src/lib/api.ts`.
- **Data fetching:** TanStack Query (`useQuery` / `useMutation`); invalidate related query keys on mutation success.
- **Client state:** Zustand (`auth-store`, `theme-store`).
- **i18n:** `next-intl`; primary copy in `frontend/messages/en-IN.json` (other locales exist; update en-IN for new strings).
- **Styling:** Tailwind + CSS variables (`--brand`, `--surface`, `--text-primary`, etc.); shared UI in `frontend/src/components/ui.tsx` and `enterprise-ui.tsx`.
- **Manager promos / home:** `manager-home-cta-themes.css`, `manager-home-glance.css` imported from `globals.css`; compact promo components under `components/manager/`.
- **Branch scope:** Manager pages use `user.branchId`; pass `branchIds: [branchId]` to analytics APIs.
- **Admin scope:** `useAdminBranchSelection()` + `ScopeFilterBar` for date range and branch multi-select.

### 5.3 Backend

- **Layers:** controller → service → repository; DTOs in `dto/`; enums in `domain/enums/`.
- **Authorization:** `SecurityUtils.assertBrandAdminOrAbove()`, `isManagerRole()`, `assertBranchAccess(branchId)` — enforce server-side, not only UI. Branch target performance uses manager branch scoping (same idea as `AnalyticsService.resolveBranchIds`).
- **Manager expenditure:** restrict category on create; filter list by `managerRecorded`.
- **Analytics:** `GET /api/v1/analytics/dashboard`, `.../staff-promo-sales`, etc. — date range via `startDate` / `endDate`.
- **Platform customer usage:** `PlatformUsageAnalyticsService`, `ProductUsageSqlSupport`, `ProductUsageRollupService`, `ProductTelemetryIngestService` — see **§4.3.1**; never glue SQL with adjacent text blocks without explicit spaces before `GROUP BY` / function names.
- **Scratch gating:** `Branch.scratchCardEnabled` — when false, **no new card issue** and empty active-campaign list for managers; redeem allowed for a card already tied to the current bill.
- **Local profile:** `mvn spring-boot:run -Dspring-boot.run.profiles=local` (requires Docker Postgres/Redis from `docker compose up -d` at monorepo root).

### 5.4 Feature flags / ops

- **Scratch cards:** Shipped; **disabled by default per branch** until **Admin → Branches → Enable scratch-card rewards at walk-in**. Admin configures campaigns under **Scratch cards**.
- **Ad-hoc SQL/CSV in `backend/scripts/`** — operational audits, not part of app deploy.

---

## 6. UX and design principles

### 6.1 Manager experience (primary)

- **Mobile-first, no horizontal scroll for primary KPIs** — use **2×2 grids** on small screens; full row of four only on larger breakpoints.
- **Thumb-friendly** — min tap targets (~44px / `min-h-11`), bottom navigation, FAB for walk-in where appropriate.
- **Information density without clutter** — compact promo cards: icon | title + subtitle + feature tags | kicker + action pill; avoid tall glass cards that push content below the fold.
- **Clear money story** — show incentive amounts (₹50 membership, up to ₹500 package) on CTAs; staff must be **credited** on sell flows.
- **Target motivation** — traffic-light target chip with subtle motion (pulse / nudge / glow); respect `prefers-reduced-motion`.
- **Payment closure** — after pay, full-screen success (no walk-in chrome behind); one primary **Done** back to manager home.
- **Separation of concerns** — managers log **daily branch expenses**; CEOs see **full P&L expenditure** in admin finance.
- **Defaults that match floor rhythm** — home KPIs default to **today vs yesterday**; optional month ranges via constrained date picker.

### 6.2 Admin experience

- **Overview-first** — command bar, KPI strip, branch comparison, employee tables, action rails for recommendations.
- **Filters visible** — date preset + branch scope on dashboard widgets; consistent `ProductDateRange` presets (`today`, `last_30_days`, etc. in `lib/date-range.ts`).
- **Desktop density** — tables, teasers linking to deep modules (finance, services, bookings).

### 6.3 Visual system

- **Antrahq / tenant theming** — `theme-store` + CSS variables; optional accent from tenant `primaryColor`.
- **Semantic color** — emerald revenue, violet/purple walk-ins, amber tickets, rose/green deltas for trends.
- **Motion** — subtle pulse on incentive CTAs; respect `prefers-reduced-motion` in promo CSS.
- **Accessibility** — meaningful `aria-labelledby` on sections; don’t rely on color alone for trends (icons + % text).

### 6.4 Copy and locale

- Indian currency formatting via shared `formatCurrency` / locale kit.
- Short mobile labels (e.g. “vs prev. day”) with full text on larger screens where implemented.

---

## 7. Deployment: local → production

### 7.1 Pre-deploy checklist

**Fast path (use this first):** from the monorepo root, `bash scripts/verify.sh` runs only what changed — backend unit tests, frontend typecheck + lint of changed files, locale JSON validity and `node scripts/smoke-api.mjs` (a ~2 s read-only regression smoke of every role plus sessions, advances, leave and busy hours) when the local API is up. `--all` checks both apps before a deploy. These scripts live in the monorepo root `scripts/` (local, not in a repo); add a smoke check for each feature you ship.

**Backend** (from `salon-platform/backend/`):

```bash
mvn test
# optional: mvn -q spring-boot:run -Dspring-boot.run.profiles=local
# if touching platform usage analytics:
bash ../scripts/verify-usage-sql-local.sh   # from repo root scripts path on dev machine
node ../scripts/verify-tenant-usage.mjs     # with API_BASE pointing at local or staging API
```

**Frontend** (from `salon-platform/frontend/`):

```bash
npm run build -- --webpack
```

Ensure:

- Production build includes intended routes (e.g. `/scratch`, `/manager/walk-in`).
- `.env.local` is **not** relied on in CI (production build uses env in GitHub Actions).
- Staged files match intent (no accidental scripts or secrets).

### 7.2 Git push (triggers prod)

**Backend:**

```bash
cd salon-platform/backend
git add <files>
git commit -m "..."
git push origin main
```

**Frontend:**

```bash
cd salon-platform/frontend
git add <files>
git commit -m "..."
git push origin main
```

Each push to **`main`** runs GitHub Actions:

| Workflow | What it does |
|----------|----------------|
| `backend/.github/workflows/deploy.yml` | Build ARM Docker image → push ECR → SSM run `/opt/salon-platform/scripts/deploy.sh backend` on prod app host |
| `frontend/.github/workflows/deploy.yml` | `npm ci` + build with `NEXT_PUBLIC_API_URL=https://api.antrahq.com` → sync `out/` to S3 `__app/` → CloudFront invalidation `/*`; verifies bundles contain `api.antrahq.com` and not `localhost:8080` |

Monitor:

```bash
gh run list --repo sumitsuri/salon-platform-backend --limit 3
gh run list --repo sumitsuri/salon-platform-frontend --limit 3
```

### 7.3 Local verification (restart dev servers)

From monorepo root, typical flow:

```bash
# Infrastructure
docker compose up -d

# Kill old dev ports
lsof -ti:8080 | xargs kill -9 2>/dev/null
lsof -ti:3000 | xargs kill -9 2>/dev/null

# Backend
cd backend && mvn -q spring-boot:run -Dspring-boot.run.profiles=local

# Frontend (separate terminal)
cd frontend && npm run dev
```

- API: http://localhost:8080  
- App: http://localhost:3000  
- Manager home: http://localhost:3000/manager  

Frontend `.env.local`:

```
NEXT_PUBLIC_API_URL=http://localhost:8080
```

### 7.4 Post-deploy smoke (manager + admin)

1. Manager home — **three earn promos on top**, then glance: date selector, **target chip** (shows MTD vs branch target when set), 4 KPIs.  
2. Walk-in — pay flow → **full-screen payment complete** (amount, review QR, Done).  
3. Walk-in scratch — **hidden** until branch scratch enabled in admin; then billing modal, claim-on-bill (no auto-redeem on reveal).  
4. Sell membership — requires staff seller; API accepts `soldByStaffId`.  
5. Manager expenditure — only manager-logged daily lines.  
6. Admin → branch edit — **scratch toggle**; Admin → **Scratch cards** campaigns.  
7. Admin finance — full expenditure including rent/salary.  
8. Hard refresh or incognito if CloudFront cache lingers (~1–2 minutes after invalidation).

### 7.5 When backend vs frontend must ship together

- **API contract changes** (new fields, manager-only filters): deploy **backend first**, then frontend.  
- **UI-only** (layout, copy, CSS): frontend-only deploy is safe.  
- **Schema patches**: backend deploy applies SQL on startup — no manual migration step in normal flow.

---

## 8. Key files quick reference

| Topic | Location |
|-------|----------|
| API client & types | `frontend/src/lib/api.ts` |
| Auth & role routing | `frontend/src/lib/auth-store.ts` |
| Date ranges (admin) | `frontend/src/lib/date-range.ts` |
| Manager home date rules | `frontend/src/lib/manager-home-date-range.ts` |
| Manager incentives | `frontend/src/lib/manager-home-sell-incentives.ts` |
| Manager home UI | `frontend/src/components/manager/ManagerHomeGlanceSection.tsx`, `ManagerHomeFloorActions.tsx`, `ManagerHomeTargetChip.tsx` |
| Walk-in payment success | `frontend/src/app/manager/walk-in/WalkInPaymentCompleteModal.tsx` |
| Walk-in scratch billing | `frontend/src/app/manager/walk-in/WalkInScratchPanel.tsx`, `BillingScratchModal.tsx`, `frontend/src/components/scratch/ScratchCardFlow.tsx` |
| Branch target API | `backend/.../BranchPerformanceService.java`, `BranchController` `/performance/targets` |
| Scratch footfall API | `backend/.../ScratchFootfallService.java`, `ScratchCardController`, `ScratchCampaignController` |
| Branch scratch flag | `backend/.../Branch.java` `scratchCardEnabled`, `BranchSchemaPatch` |
| Expenditure service | `backend/.../ExpenditureService.java` |
| Staff promo analytics | `backend/.../StaffPromoSalesAnalyticsService.java` |
| **Platform customer usage** | **§4.3.1** — `PlatformUsageAnalyticsService.java`, `PlatformUsageController.java`, `ProductUsageSqlSupport.java`, `ProductUsageRollupService.java`, `ProductTelemetryIngestService.java`, `route-feature-map.ts`, `frontend/src/modules/platform/usage/*`, `scripts/verify-tenant-usage.mjs`, `scripts/verify-usage-sql-local.sh` |
| Team requests (leave + advances) | **§4.2.1** — `SalaryAdvanceService.java`, `SalaryAdvanceRules.java`, `SalaryAdvanceController.java`, `LeaveService.java`, `SalaryAdvanceSchemaPatch.java`; `frontend/src/components/admin/requests/*`, `frontend/src/components/employee/StaffAdvanceSection.tsx` |
| Sales forecast and stock readiness | **§4.2.6** — `forecast/*`; `frontend/src/components/admin/forecast/*` |
| Busy hours (demand vs staffing) | **§4.2.3** — `DemandAnalyzer.java`, `DemandInsightsService.java`; `frontend/src/components/admin/busy/*` |
| Ask Antra (owner chat assistant) | **§4.2.4** — `copilot/*` (`CopilotService`, `CopilotToolbox`, `BedrockLlmClient`); `frontend/src/components/admin/assistant/*` |
| Deploy workflows | `frontend/.github/workflows/deploy.yml`, `backend/.github/workflows/deploy.yml` |

---

## 9. Demo credentials (local / seeded)

See `backend/README.md` and root `README.md`:

| Role | Email | Password |
|------|-------|----------|
| Platform Admin | platform@salonplatform.local | admin123 |
| Brand CEO | ceo@demo-brand.local | ceo123 |
| Lithos Manager | manager.lithos@demo-brand.local | manager123 |
| Webcity Manager | manager.webcity@demo-brand.local | manager123 |

---

## 10. How to use this doc with Claude

When asking for enhancements:

1. State **which app** (manager / admin / platform / public).  
2. Reference **branch vs brand scope** and **mobile vs desktop**.  
3. Call out if change needs **backend + frontend** or UI-only.  
4. For manager money features, check **expenditure** and **incentive** rules above.  
5. For **platform customer usage** (`/platform/usage`), read **§4.3.1** and run verify scripts before pushing backend analytics changes.  
6. After implementation, run **build/test** and follow **§7** for prod push.

Keep this file updated when adding major modules or changing deploy topology.
