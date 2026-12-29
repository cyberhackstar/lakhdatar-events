import 'zone.js';
import 'zone.js/testing';
import { TestBed } from '@angular/core/testing';
import { of, Subject } from 'rxjs';
import { describe, expect, it, vi } from 'vitest';
import { ApiService } from '../../core/api/api.service';
import { ArtistOption } from '../../core/api/api.models';
import { ArtistPanelComponent } from './artist-panel.component';

describe('Artist lineup', () => {
  it('refreshes after a save and ignores late results after switching events', async () => {
    const artist = {id:'jazz',name:'Studio Trio',genre:'Jazz',bio:'Local band'};
    const results = new Subject<ArtistOption[]>();
    const api = {
      artistOptions:vi.fn().mockReturnValueOnce(of([])).mockReturnValueOnce(results).mockReturnValue(of([])),
      saveArtist:vi.fn().mockReturnValue(of(artist.id))
    };
    TestBed.configureTestingModule({providers:[{provide:ApiService,useValue:api}]});
    const fixture = TestBed.createComponent(ArtistPanelComponent);
    fixture.componentRef.setInput('eventId','first');
    fixture.autoDetectChanges();
    fixture.componentInstance.save({...artist,id:''});
    results.next([{artist,selected:true,followers:3}]);
    await fixture.whenStable();
    expect(fixture.nativeElement.textContent).toContain('On lineup');
    expect(fixture.nativeElement.textContent).toContain('3 followers');
    fixture.componentRef.setInput('eventId','second');
    fixture.detectChanges();
    results.next([{artist,selected:true,followers:4}]);
    await fixture.whenStable();
    expect(fixture.nativeElement.textContent).not.toContain('Studio Trio');
    expect(api.artistOptions).toHaveBeenLastCalledWith('second');
  });
});
