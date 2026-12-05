import { TestBed } from '@angular/core/testing';
import { App } from './app';
import { PowerBiAuthService } from './powerbi-auth.service';

describe('App', () => {
  beforeEach(async () => {
    await TestBed.configureTestingModule({
      imports: [App],
      // Never resolves: keeps the test from signing in or calling Power BI.
      providers: [{ provide: PowerBiAuthService, useValue: { getToken: () => new Promise(() => {}) } }],
    }).compileComponents();
  });

  it('should create the app', () => {
    const fixture = TestBed.createComponent(App);
    expect(fixture.componentInstance).toBeTruthy();
  });

  it('should render the header and sign-in status', async () => {
    const fixture = TestBed.createComponent(App);
    await fixture.whenStable();
    const el = fixture.nativeElement as HTMLElement;
    expect(el.querySelector('h1')?.textContent).toContain('Workflow analytics');
    expect(el.querySelector('.status')?.textContent).toContain('Signing in');
  });
});
