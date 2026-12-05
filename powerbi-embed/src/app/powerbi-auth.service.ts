import { Injectable } from '@angular/core';
import {
  AccountInfo,
  createStandardPublicClientApplication,
  InteractionRequiredAuthError,
  IPublicClientApplication,
} from '@azure/msal-browser';
import { embedSettings } from './embed.config';

/**
 * Entra ID sign-in for the Power BI REST API (user owns data), using the redirect flow.
 * Nothing here redirects on its own: the landing page starts sign-in when the user asks for it.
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

  /** The signed-in account, if any. Also completes a sign-in that is returning from Microsoft. */
  async restore(): Promise<AccountInfo | null> {
    const msal = await this.client();
    const redirectResult = await msal.handleRedirectPromise();
    const account = redirectResult?.account ?? msal.getAllAccounts()[0] ?? null;
    if (account) {
      msal.setActiveAccount(account);
    }
    return account;
  }

  /** Leaves the page for the Microsoft sign-in page, which always asks which account to use. */
  async signIn(): Promise<void> {
    const msal = await this.client();
    await msal.loginRedirect({ scopes: embedSettings.scopes, prompt: 'select_account' });
  }

  /** Resolves with a token, or starts a redirect when Microsoft needs the user again (then never resolves). */
  async getToken(account: AccountInfo): Promise<string> {
    const msal = await this.client();
    try {
      const result = await msal.acquireTokenSilent({ scopes: embedSettings.scopes, account });
      return result.accessToken;
    } catch (e) {
      if (e instanceof InteractionRequiredAuthError) {
        await msal.acquireTokenRedirect({ scopes: embedSettings.scopes, account });
        return new Promise(() => {});
      }
      throw e;
    }
  }

  /**
   * Signs out of this app only: forgets the account and its tokens in this tab. The user stays signed in
   * to Microsoft elsewhere, and the next sign-in asks which account to use.
   */
  async signOut(): Promise<void> {
    const msal = await this.client();
    await msal.clearCache();
    msal.setActiveAccount(null);
  }
}
