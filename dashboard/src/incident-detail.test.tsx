import {cleanup,fireEvent,render,screen} from '@testing-library/react';
import {QueryClient,QueryClientProvider} from '@tanstack/react-query';
import {afterEach,expect,it,vi} from 'vitest';
import App from './ui';
const incident='11111111-1111-1111-1111-111111111111';
const candidate='33333333-3333-3333-3333-333333333333';
vi.mock('./api',()=>({
 api:async(path:string)=>{
  if(path==='/api/session')return {authenticated:true,role:'reviewer',csrf:'csrf'};
  if(path.startsWith('/api/reports/incidents?'))return {items:[],total:0};
  if(path===`/api/reports/incidents/${incident}`)return {incident:{id:incident,bank:'demo-bank',operation:'LOGIN',status:'NEEDS_REVIEW',evidence:[]},diagnosis:{status:'COMPLETED',triage:{classification:'VERIFIED_LAYOUT_MISMATCH',repairEligible:true,reason:'VERIFIED_LAYOUT',action:'Continue with evidence-backed investigation'},investigations:[{job:'22222222-2222-2222-2222-222222222222',state:'COMPLETED',model:'fake-model',createdAt:'2026-12-01T10:00:00Z',findings:{disposition:'FINDINGS',facts:[{statement:'Observed empty locator result.',evidence:['e1']}],hypotheses:[{cause:'Changed form identifier.',impact:'The login step stops.',evidence:['e1'],counterEvidence:['e2'],source:[{evidence:'e1',file:'src/Login.java',firstLine:10,lastLine:12}]}],unresolved:['Confirm behavior on alternate layout.'],repairPlan:[{change:'Support the observed identifier.',test:'Exercise both layouts.',source:[{evidence:'e1',file:'src/Login.java',firstLine:10,lastLine:12}]}]}},{job:'44444444-4444-4444-8444-444444444444',state:'COMPLETED',model:'fake-coder',parentInvestigation:'22222222-2222-2222-2222-222222222222'}],modelTurns:[]},historicalKnowledge:{status:'AVAILABLE',retrievalAvailable:true,prompts:[{job:'22222222-2222-2222-2222-222222222222',agent:'INVESTIGATION',step:1,allocation:{inputUnits:12000,targetUnits:15232,currentOnlyUnits:11700,decisions:{[candidate]:'INCLUDED'}}},{job:'44444444-4444-4444-8444-444444444444',agent:'CODING',step:1,allocation:{inputUnits:15190,targetUnits:15232,currentOnlyUnits:15190,decisions:{[candidate]:'CONTEXT_LIMIT'}}}],matches:[{job:'22222222-2222-2222-2222-222222222222',candidate,summary:'Earlier verified form selector repair',similarity:0.912345,eligible:true,model:'local-mini',revision:'r1',bank:'demo-bank',operation:'LOGIN',category:'SELECTOR'},{job:'44444444-4444-4444-8444-444444444444',candidate,summary:'Earlier verified form selector repair',similarity:0.87654,eligible:true,model:'local-mini',revision:'r1',bank:'demo-bank',operation:'LOGIN',category:'SELECTOR'}]},candidates:[{job:candidate,summary:'Update login selector',changedFiles:['src/Login.java'],candidateDigest:'a'.repeat(64),patchDigest:'b'.repeat(64),sourceRevision:'r1',validationRun:'55555555-5555-5555-8555-555555555555',validationStatus:'PASSED'}],validations:[],reviews:[]};
  if(path==='/api/review')return [];
  if(path===`/api/review/${candidate}`)return {candidate:{job:candidate,incident,summary:'Update login selector',files:[{path:'src/Login.java',originalSha256:'a'.repeat(64)}],source:{commit:'r1'},diff:'--- a/src/Login.java\n+++ b/src/Login.java\n@@ -1 +1 @@\n-public class Login { String id = "old"; }\n+public class Login { String id = "new"; }'},candidateHash:'c'.repeat(64),validation:{state:'PASSED',run:'55555555-5555-5555-8555-555555555555',report:{checks:[]}},previousValidations:[]};
  if(path==='/api/reports/usage')return {dispatches:0,inputTokens:0,outputTokens:0};
  return {};
 },login:async()=>({}),setCsrf:()=>{}}));
afterEach(()=>{cleanup();window.history.replaceState(null,'','/')});
it('renders direct-linked structured incident tabs and grouped advisory history',async()=>{
 window.history.replaceState(null,'',`/#/incidents/${incident}`);
 render(<QueryClientProvider client={new QueryClient({defaultOptions:{queries:{retry:0}}})}><App/></QueryClientProvider>);
 expect(await screen.findByRole('heading',{name:'demo-bank · LOGIN'})).toBeInTheDocument();
 expect(screen.getByText('VERIFIED_LAYOUT_MISMATCH')).toBeInTheDocument();
 expect(screen.getByText('Eligible for investigation')).toBeInTheDocument();
 expect(screen.getByText('Continue with evidence-backed investigation')).toBeInTheDocument();
 for(const tab of ['Summary','Investigation','Evidence','Historical Knowledge','Repair','Validation','Timeline'])expect(screen.getByRole('tab',{name:tab})).toBeInTheDocument();
 fireEvent.click(screen.getByRole('tab',{name:'Investigation'}));
 expect(await screen.findByText('Observed empty locator result.')).toBeInTheDocument();expect(screen.getByText('Changed form identifier.')).toBeInTheDocument();expect(screen.getByText(/Counter-evidence/)).toBeInTheDocument();expect(screen.getAllByText(/src\/Login.java:10–12/).length).toBeGreaterThan(0);expect(screen.getByText('Unresolved questions')).toBeInTheDocument();expect(screen.getByText(/fake-model/)).toBeInTheDocument();expect(screen.getByText('Raw findings JSON').closest('details')).not.toHaveAttribute('open');
 fireEvent.click(screen.getByRole('tab',{name:'Historical Knowledge'}));expect(await screen.findByText('0.9123')).toBeInTheDocument();expect(screen.getByText('Cosine similarity ranks retrieved text; it is not confidence or a repair-success probability.')).toBeInTheDocument();expect(screen.getByText('Investigation Agent')).toBeInTheDocument();expect(screen.getByText('Coding Agent')).toBeInTheDocument();
 expect(screen.getByText('Prompt inclusion by model turn')).toBeInTheDocument();
 expect(screen.getByText(/Included in prompt/)).toBeInTheDocument();
 expect(screen.getByText(/Excluded by context limit/)).toBeInTheDocument();
 expect(screen.getByText(/12000 \/ 15232 input units/)).toBeInTheDocument();
});
it('offers Java-highlighted unified and side-by-side candidate diffs',async()=>{
 window.history.replaceState(null,'',`/#/incidents/${incident}`);
 render(<QueryClientProvider client={new QueryClient({defaultOptions:{queries:{retry:0}}})}><App/></QueryClientProvider>);
 fireEvent.click(await screen.findByRole('tab',{name:'Repair'}));fireEvent.click(await screen.findByRole('button',{name:/Open candidate review/}));
 expect(await screen.findByRole('button',{name:'Unified'})).toBeInTheDocument();expect(screen.getByRole('button',{name:'Side by side'})).toBeInTheDocument();expect(document.querySelector('.java-keyword')).not.toBeNull();
 fireEvent.click(screen.getByRole('button',{name:'Side by side'}));expect(screen.getByLabelText('Side-by-side Java diff')).toBeInTheDocument();expect(screen.getByText('Original')).toBeInTheDocument();expect(screen.getByText('Candidate')).toBeInTheDocument();
});
