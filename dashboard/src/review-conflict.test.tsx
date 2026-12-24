import {cleanup,fireEvent,render,screen,waitFor} from '@testing-library/react';
import {QueryClient,QueryClientProvider} from '@tanstack/react-query';
import {afterEach,describe,expect,it,vi} from 'vitest';
import App from './ui';

const fixture=vi.hoisted(()=>({decisionSent:false}));
const job='33333333-3333-3333-3333-333333333333';
const incident='44444444-4444-4444-4444-444444444444';
const oldHash='a'.repeat(64),newHash='b'.repeat(64);
vi.mock('./api',()=>({
 api:async(path:string,init:any={})=>{
  if(path==='/api/session')return {authenticated:true,role:'reviewer',csrf:'csrf'};
  if(path==='/api/runtime')return {executionMode:'offline',publication:'SIMULATED',publicationRepository:null};
  if(path==='/api/overview')return {total:0,complete:true,byStatus:{}};
  if(path.startsWith('/api/reports/incidents?'))return {items:[],total:0};
  if(path==='/api/reports/usage')return {dispatches:0,inputTokens:0,outputTokens:0,reservedMicrodollars:0};
  if(path==='/api/review')return [{job,incident,summary:'Synthetic selector repair'}];
  if(path===`/api/review/${job}`)return {
   candidate:{job,incident,summary:'Synthetic selector repair',files:[],source:{commit:'pinned-revision'},diff:'@@ patch'},
   candidateHash:fixture.decisionSent?newHash:oldHash,
   validation:{state:'PASSED',run:'55555555-5555-5555-5555-555555555555',report:{checks:[]}},previousValidations:[]
  };
  if(path===`/api/reports/incidents/${incident}`)return {incident:{id:incident,evidence:[]},diagnosis:{investigations:[]},historicalKnowledge:{matches:[]}};
  if(path===`/api/review/${job}/decision`&&init.method==='POST'){
   fixture.decisionSent=true;
   throw Object.assign(new Error('stale state'),{status:409});
  }
  return {};
 },login:async()=>({csrf:'csrf',role:'reviewer'}),setCsrf:()=>{}
}));
afterEach(()=>{cleanup();fixture.decisionSent=false});

describe('review conflict handling',()=>{
 it('clears stale confirmation, refreshes the candidate, and requires a new approval step',async()=>{
  const queryClient=new QueryClient({defaultOptions:{queries:{retry:0}}});
  render(<QueryClientProvider client={queryClient}><App/></QueryClientProvider>);
  fireEvent.click(await screen.findByRole('button',{name:'Repair review'}));
  fireEvent.click(await screen.findByRole('button',{name:/Synthetic selector repair/}));
  await screen.findByText(/Candidate patch/);
  await waitFor(()=>expect(screen.getByRole('button',{name:'Approve'})).toBeEnabled());
  fireEvent.click(screen.getByRole('button',{name:'Approve'}));
  fireEvent.click(screen.getByRole('button',{name:'Confirm'}));
  await waitFor(()=>expect(screen.queryByText(/Confirm approve of this exact candidate/)).not.toBeInTheDocument());
  expect(await screen.findByText(newHash)).toBeInTheDocument();
  expect(await screen.findByText(/Candidate state changed/)).toBeInTheDocument();
  fireEvent.click(screen.getByRole('button',{name:'Approve'}));
  expect(await screen.findByText(/Confirm approve of this exact candidate/)).toBeInTheDocument();
 });
});
