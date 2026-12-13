import { bootstrapApplication } from '@angular/platform-browser';

import { App } from './app/app';
import { appConfig } from './app/app.config';
import { AppConfig } from './app/core/config';

// Read the runtime config first (public/config.json, served next to index.html),
// then start Angular with it. See core/config.ts for why it isn't compiled in.
fetch('/config.json', { cache: 'no-store' })
  .then((response) => response.json() as Promise<AppConfig>)
  .then((config) => bootstrapApplication(App, appConfig(config)))
  .catch((err) => console.error(err));
