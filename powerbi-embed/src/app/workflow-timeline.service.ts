import { Injectable } from '@angular/core';
import { embedSettings } from './embed.config';
import { RecentWorkflow, WorkflowTimeline } from './workflow-timeline.model';

/**
 * Calls the backend API, which runs a single-partition Cosmos DB query for one controlRecordId.
 * Power BI never touches Cosmos; this is the only path to the live operational log.
 */
@Injectable({ providedIn: 'root' })
export class WorkflowTimelineService {
  async timeline(controlRecordId: string): Promise<WorkflowTimeline> {
    const res = await fetch(
      `${embedSettings.timelineApi}/api/workflows/${encodeURIComponent(controlRecordId)}/timeline`,
    );
    if (res.status === 404) {
      throw new Error(`No events in the operational log for ${controlRecordId}.`);
    }
    if (!res.ok) {
      throw new Error(`Timeline API returned ${res.status}.`);
    }
    return res.json();
  }

  /** Demo aid for the stub report only. */
  async recentWorkflows(limit = 60): Promise<RecentWorkflow[]> {
    const res = await fetch(`${embedSettings.timelineApi}/api/demo/recent-workflows?limit=${limit}`);
    if (!res.ok) {
      throw new Error(`Timeline API returned ${res.status}.`);
    }
    return res.json();
  }
}
