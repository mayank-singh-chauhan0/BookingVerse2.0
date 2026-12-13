# FlashSeat frontend (Angular 22)

The customer web app: events, live seat map, waiting room, checkout, my bookings.
Full walkthrough: [docs/stages/06-frontend.md](../docs/stages/06-frontend.md).

No Node.js needed on Windows. The helper script runs Node in Docker:

```powershell
.\scripts\dev.ps1 app-up     # everything, frontend included, on http://localhost:4200
.\scripts\dev.ps1 ui-test    # unit tests (Vitest) + production build
.\scripts\dev.ps1 ui-dev     # dev server with live reload on :4200 (stop the frontend container first)
```

With Node 24 installed locally: `npm install`, `npm start`, `npm test`.
