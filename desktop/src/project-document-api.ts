export interface DocumentCatalog { revision: string; branch: string; skills: string[]; }
export interface DocumentVersion { revision: string; branch: string; content: string | null; }
export interface DocumentEdit { expectedRevision: string; expectedBranch: string; skill: string | null; content: string; }
