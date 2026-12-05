/** One state transition of a workflow, as returned by the timeline API. */
export interface TimelineEvent {
  id: string;
  eventType: string;
  fromState: string | null;
  toState: string;
  timestamp: string;
  /** How long the workflow sat in fromState. Absent on the first transition. */
  timeInFromStateMs?: number;
  slaMs?: number;
  slaBreached?: boolean;
  /** False when the workflow definition does not allow this move. */
  declaredTransition: boolean;
}

/** Every transition of one workflow, read live from the operational log. */
export interface WorkflowTimeline {
  controlRecordId: string;
  workflowType: string;
  displayName: string;
  definitionVersion: number | null;
  currentState: string;
  terminal: boolean;
  started: string;
  lastUpdated: string;
  outcome?: string;
  outcomeCategory?: 'SUCCESS' | 'FAILURE' | 'CANCELLED' | 'UNKNOWN';
  variables: Record<string, string | number | boolean | null>;
  events: TimelineEvent[];
}

/** A row of the stub report: a workflow recently seen on the stream. */
export interface RecentWorkflow {
  controlRecordId: string;
  workflowType: string;
  definitionVersion: number;
  currentState: string;
  lastEvent: string;
  lastUpdated: string;
  variables: Record<string, string>;
}
