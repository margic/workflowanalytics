import { TestBed } from '@angular/core/testing';
import { App } from './app';
import { PowerBiAuthService } from './powerbi-auth.service';

describe('App', () => {
  beforeEach(async () => {
    await TestBed.configureTestingModule({
      imports: [App],
      // Nobody is signed in: keeps the test from calling Microsoft or Power BI.
      providers: [{ provide: PowerBiAuthService, useValue: { restore: () => Promise.resolve(null) } }],
    }).compileComponents();
  });

  it('should create the app', () => {
    const fixture = TestBed.createComponent(App);
    expect(fixture.componentInstance).toBeTruthy();
  });

  it('should show the landing page with a sign-in button when signed out', async () => {
    const fixture = TestBed.createComponent(App);
    await fixture.whenStable();
    fixture.detectChanges();
    const el = fixture.nativeElement as HTMLElement;
    expect(el.querySelector('h1')?.textContent).toContain('Workflow analytics');
    expect(el.querySelector('.landing button.primary')?.textContent).toContain('Sign in');
    expect(el.querySelector('powerbi-report')).toBeNull();
  });
});
