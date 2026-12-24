import {cleanup,fireEvent,render,screen,waitFor} from '@testing-library/react';
import {QueryClient,QueryClientProvider} from '@tanstack/react-query';
import {afterEach,describe,expect,it,vi} from 'vitest';
import App from './ui';

const fixture=vi.hoisted(()=>({calls:[] as any[],publication:"SIMULATED",holdRevalidation:false,release:(()=>{}) as ()=>void,holdSource:false,releaseSource:(()=>{}) as ()=>void}));
const job='33333333-3333-3333-3333-333333333333';
const incident='44444444-4444-4444-4444-444444444444';
const sourcePath='bank-scripts/mock-bank-v1/src/main/java/local/example/Example.java';
vi.mock('./api',()=>({
 api:async(path:string,init:any={})=>{
  if(path==='/api/session')return {authenticated:true,role:'reviewer',csrf:'csrf'};
  if(path==='/api/runtime')return {executionMode:'offline',publication:fixture.publication,publicationRepository:fixture.publication==='GITHUB'?'example/repairs':null};
  if(path==='/api/overview')return {total:0,complete:true,byStatus:{}};
  if(path.startsWith('/api/reports/incidents?'))return {items:[],total:0};
  if(path==='/api/reports/usage')return {dispatches:0,inputTokens:0,outputTokens:0,reservedMicrodollars:0};
  if(path==='/api/review')return [{job,incident,summary:'Synthetic repair'}];
  if(path===`/api/review/${job}`)return {candidate:{job,incident,summary:'Synthetic repair',files:[{path:sourcePath,originalSha256:'a'.repeat(64)}],source:{commit:'pinned-revision'},diff:'@@ patch'},candidateHash:'b'.repeat(64),validation:{state:'PASSED',run:'55555555-5555-5555-5555-555555555555',report:{checks:[]}},previousValidations:[],review:fixture.publication==='SIMULATED'?{publicationState:'FAILED',publicationMode:'SIMULATED'}:null};
  if(path===`/api/reports/incidents/${incident}`)return {incident:{id:incident,evidence:[]},diagnosis:{investigations:[]},historicalKnowledge:{matches:[]}};
  if(path===`/api/review/${job}/source?path=${encodeURIComponent(sourcePath)}`){if(fixture.holdSource)return new Promise(resolve=>{fixture.releaseSource=()=>resolve('class Example { int value = 1; }')});return 'class Example { int value = 1; }'};
  if(path.startsWith(`/api/review/${job}/`)&&init.method==='POST'){
   const call={path,body:JSON.parse(init.body||'{}')};fixture.calls.push(call);
   if(path.endsWith('/revalidate')&&fixture.holdRevalidation)return new Promise(resolve=>{fixture.release=()=>resolve({state:'QUEUED'})});
   return {state:'QUEUED'};
  }
  return {};
 },login:async()=>({csrf:'csrf',role:'reviewer'}),setCsrf:()=>{}
}));
afterEach(()=>{cleanup();fixture.calls.length=0;fixture.publication="SIMULATED";fixture.holdRevalidation=false;fixture.release=()=>{};fixture.holdSource=false;fixture.releaseSource=()=>{}});
function setup(){const client=new QueryClient({defaultOptions:{queries:{retry:0}}});render(<QueryClientProvider client={client}><App/></QueryClientProvider>)}
async function openCandidate(){fireEvent.click(await screen.findByRole('button',{name:'Repair review'}));fireEvent.click(await screen.findByRole('button',{name:/Synthetic repair/}));await screen.findByText(/Candidate patch/)}

describe('review actions',()=>{
 it('calls backend revalidation, rejection, manual revision, and publication retry contracts',async()=>{
  const uuid=vi.spyOn(crypto,'randomUUID').mockReturnValueOnce('66666666-6666-4666-8666-666666666666').mockReturnValueOnce('77777777-7777-4777-8777-777777777777');
  const alert=vi.spyOn(window,'alert').mockImplementation(()=>{});
  setup();await openCandidate();
  fireEvent.click(screen.getByRole('button',{name:'Revalidate'}));
  await waitFor(()=>expect(fixture.calls.some(x=>x.path.endsWith('/revalidate'))).toBe(true));
  const revalidation=fixture.calls.find(x=>x.path.endsWith('/revalidate')).body;
  expect(revalidation).toMatchObject({request:'66666666-6666-4666-8666-666666666666',run:'55555555-5555-5555-5555-555555555555',candidateHash:'b'.repeat(64)});

  fireEvent.click(screen.getByRole('button',{name:'Reject'}));
  fireEvent.click(screen.getByRole('button',{name:'Confirm'}));
  await waitFor(()=>expect(fixture.calls.some(x=>x.path.endsWith('/decision'))).toBe(true));
  expect(fixture.calls.find(x=>x.path.endsWith('/decision')).body).toMatchObject({decision:'REJECT',run:revalidation.run,candidateHash:'b'.repeat(64)});

  fireEvent.change(screen.getByLabelText(/Manual revision/),{target:{value:JSON.stringify({[sourcePath]:'class Example { int value = 2; }'})}});
  fireEvent.click(screen.getByRole('button',{name:'Submit revised candidate'}));
  await waitFor(()=>expect(fixture.calls.some(x=>x.path.endsWith('/revision'))).toBe(true));
  const revision=fixture.calls.find(x=>x.path.endsWith('/revision')).body;
  expect(revision).toMatchObject({candidateHash:'b'.repeat(64),request:'77777777-7777-4777-8777-777777777777'});
  expect(revision.files[0]).toMatchObject({path:sourcePath,originalSha256:'a'.repeat(64)});
  expect(revision.diff).toContain('+class Example { int value = 2; }');

  fireEvent.click(screen.getByRole('button',{name:'Retry simulated publication'}));
  await waitFor(()=>expect(fixture.calls.some(x=>x.path.endsWith('/publication/retry'))).toBe(true));
  expect(uuid).toHaveBeenCalled();alert.mockRestore();
 });

 it('names and binds the real GitHub destination in the approval confirmation',async()=>{
  fixture.publication='GITHUB';setup();await openCandidate();
  const approve=screen.getByRole('button',{name:'Approve'});
  await waitFor(()=>expect(approve).toBeEnabled());
  fireEvent.click(approve);
  expect(screen.getByText(/Approval queues a real GitHub pull request/)).toBeVisible();
  expect(fixture.calls).toHaveLength(0);
  fireEvent.click(screen.getByRole('button',{name:'Confirm'}));
  await waitFor(()=>expect(fixture.calls.find(x=>x.path.endsWith('/decision'))?.body).toMatchObject({
   decision:'APPROVE',publicationMode:'GITHUB',publicationRepository:'example/repairs',
   run:'55555555-5555-5555-5555-555555555555',candidateHash:'b'.repeat(64)
  }));
 });

 it('disables duplicate revalidation while its request is pending',async()=>{
  fixture.holdRevalidation=true;setup();await openCandidate();
  const button=screen.getByRole('button',{name:'Revalidate'});fireEvent.click(button);
  await waitFor(()=>expect(button).toBeDisabled());
  fireEvent.click(button);expect(fixture.calls.filter(x=>x.path.endsWith('/revalidate'))).toHaveLength(1);
  fixture.release();await waitFor(()=>expect(button).not.toBeDisabled());
 });
});

it('prevents duplicate manual revision submissions while source is being fetched',async()=>{
 fixture.holdSource=true;setup();await openCandidate();
 fireEvent.change(screen.getByLabelText(/Manual revision/),{target:{value:JSON.stringify({[sourcePath]:'class Example { int value = 2; }'})}});
 const button=screen.getByRole('button',{name:'Submit revised candidate'});fireEvent.click(button);await waitFor(()=>expect(button).toBeDisabled());fireEvent.click(button);
 expect(fixture.calls.filter(x=>x.path.endsWith('/revision'))).toHaveLength(0);fixture.releaseSource();
 await waitFor(()=>expect(fixture.calls.filter(x=>x.path.endsWith('/revision'))).toHaveLength(1));
});
