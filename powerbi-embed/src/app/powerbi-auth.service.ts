import { Injectable } from '@angular/core';
import {
  AccountInfo,
  createStandardPublicClientApplication,
  InteractionRequiredAuthError,
  IPublicClientApplication,
} from '@azure/msal-browser';
import { embedSettings } from './embed.config';

/**
 * Gets an Entra ID access token for the Power BI REST API (user owns data).
 * Uses the redirect flow: on first visit the browser goes to the Microsoft sign-in page and comes back.
 */
@Injectable({ providedIn: 'root' })
export class PowerBiAuthService {
  private msal?: Promise<IPublicClientApplication>;

  private client(): Promise<IPublicClientApplication> {
    this.msal ??= createStandardPublicClientApplication({
      auth: {
        clientId: embedSettings.clientId,
        authority: `https://login.microsoftonline.com/${embedSettings.tenantId}`,
        redirectUri: embedSettings.redirectUri,
      },
      cache: { cacheLocation: 'sessionStorage' },
    });
    return this.msal;
  }

  /** Resolves with a token, or starts a redirect to sign in (the promise then never resolves). */
  async getToken(): Promise<{ token: string; account: AccountInfo }> {
    const msal = await this.client();
    const redirectResult = await msal.handleRedirectPromise();
    const account = redirectResult?.account ?? msal.getAllAccounts()[0];

    if (!account) {
      await msal.loginRedirect({ scopes: embedSettings.scopes });
      return new Promise(() => {});
    }
    msal.setActiveAccount(account);

    try {
      const result = await msal.acquireTokenSilent({ scopes: embedSettings.scopes, account });
      return { token: result.accessToken, account };
    } catch (e) {
      if (e instanceof InteractionRequiredAuthError) {
        await msal.acquireTokenRedirect({ scopes: embedSettings.scopes, account });
        return new Promise(() => {});
      }
      throw e;
    }
  }

  async signOut(): Promise<void> {
    const msal = await this.client();
    await msal.logoutRedirect();
  }
}
