import {test,expect} from '@playwright/test';
import {mkdir} from 'node:fs/promises';
import path from 'node:path';

const phase=process.env.C17_PHASE||'review';
const shots=process.env.C17_SCREENSHOTS||'.local/c17-screenshots';
async function signin(page:any,role='reviewer'){await page.goto('/');await page.getByLabel('Role').selectOption(role);await page.getByLabel('Password').fill(role==='operator'?(process.env.C17_OPERATOR_PASSWORD||''):(process.env.C17_REVIEWER_PASSWORD||''));await page.getByRole('button',{name:'Sign in'}).click();await expect(page.getByRole('heading',{name:'Overview'})).toBeVisible();}
test('integrated dashboard review and persisted report',async({page})=>{
 page.on('dialog',dialog=>{if(phase==='operator-run'&&dialog.type()==='confirm'&&dialog.message().startsWith('Run '))void dialog.accept();else void dialog.dismiss()});
 if(phase==='operator-run'){
   test.setTimeout(60000);await signin(page,'operator');await page.getByRole('button',{name:'Banks & scripts',exact:true}).click();
   await expect(page.getByRole('heading',{name:'Banks & scripts'})).toBeVisible();const responsePromise=page.waitForResponse(response=>response.url().endsWith('/api/runs'));
   await page.getByRole('button',{name:'Run script',exact:true}).click();const response=await responsePromise;expect(response.status()).toBe(200);
   const outcome=await response.json();expect(outcome.status).toBe('SUCCESS');expect(outcome.snapshot.accounts).toHaveLength(2);
   expect(outcome.snapshot.accounts.reduce((total:number,account:any)=>total+account.transactions.length,0)).toBe(10);
   await expect(page.getByText('Accounts returned')).toBeVisible();await expect(page.getByText('Transactions returned')).toBeVisible();return;
 }
 await signin(page);
 await page.waitForTimeout(300);
 if(phase==='publication-retry'){
   await page.goto(`/#/incidents/${process.env.C17_INCIDENT}`);await expect(page.getByRole('tab',{name:'Repair'})).toBeVisible({timeout:15000});
   await page.getByRole('tab',{name:'Repair'}).click();await page.getByRole('button',{name:/Open candidate review/}).first().click();
   const retry=page.waitForResponse(response=>response.url().includes('/publication/retry'));
   await page.getByRole('button',{name:'Retry simulated publication'}).click();const response=await retry;
   expect(response.status()).toBe(200);expect((await response.json()).publicationState).toBe('QUEUED');return;
 }
 if(phase==='review'){
   await page.getByRole('button',{name:'Repair review',exact:true}).click();
   await expect(page.getByRole('heading',{name:'Repair review'})).toBeVisible();
   await page.getByText(process.env.C17_CANDIDATE||'',{exact:false}).first().click();
   await expect(page.getByText(/Candidate patch/)).toBeVisible();
   await expect(page.getByText(process.env.C17_CANDIDATE_HASH||'',{exact:false}).first()).toBeVisible();
   const source=await page.evaluate(async(job:string)=>{const d=await fetch(`/api/review/${job}`).then(r=>r.json());const path=d.candidate.files[0].path;const response=await fetch(`/api/review/${job}/source?path=${encodeURIComponent(path)}`);return {status:response.status,path,body:await response.text()}},process.env.C17_CANDIDATE||'');
   expect(source.status).toBe(200);expect(source.body.length).toBeGreaterThan(0);expect(source.path).toContain('.java');
   await expect(page.getByText(/Historical repair knowledge/)).toBeVisible();
   await expect(page.getByText(/Validation checks/)).toBeVisible();
   const patchDownload=page.waitForEvent('download');await page.getByRole('button',{name:/Download exact patch/}).click();const patch=await patchDownload;expect(patch.suggestedFilename()).toMatch(/\.patch$/);
   await mkdir(shots,{recursive:true});await page.evaluate(()=>window.scrollTo(0,0));await page.screenshot({path:path.join(shots,'review-candidate.png')});
   await page.getByRole('button',{name:'Approve'}).click();const decisionResponse=page.waitForResponse(response=>response.url().includes(`/api/review/${process.env.C17_CANDIDATE}/decision`));await page.getByRole('button',{name:'Confirm',exact:true}).click();const response=await decisionResponse;expect(response.status(),`Review decision returned ${response.status()}`).toBe(200);
   const currentRun=await page.evaluate(async(job:string)=>{const d=await fetch(`/api/review/${job}`).then(r=>r.json());return d.validation?.run},process.env.C17_CANDIDATE||'');await expect.poll(async()=>page.evaluate(async(job:string)=>{const d=await fetch(`/api/review/${job}`).then(r=>r.json());return [d.review?.decision,d.review?.candidateHash,d.review?.run]},process.env.C17_CANDIDATE||'')).toEqual(['APPROVE',process.env.C17_CANDIDATE_HASH,currentRun]);
   const staleStatus=await page.evaluate(async({job,run}:{job:string;run:string})=>{const session=await fetch('/api/session').then(r=>r.json());const response=await fetch(`/api/review/${job}/decision`,{method:'POST',headers:{'Content-Type':'application/json','X-CSRF-Token':session.csrf},body:JSON.stringify({decision:'APPROVE',candidateHash:'0'.repeat(64),run,comment:'stale digest verification'})});return response.status},{job:process.env.C17_CANDIDATE||'',run:currentRun});expect(staleStatus).toBe(409);
 }else{
   await mkdir(shots,{recursive:true});
   const shot=async(name:string)=>{await page.evaluate(()=>window.scrollTo(0,0));await page.screenshot({path:path.join(shots,name),fullPage:true})};
   await shot('overview.png');
   await page.getByRole('button',{name:'Toggle theme'}).click();await expect(page.locator('.app.light')).toBeVisible();await shot('overview-light.png');await page.getByRole('button',{name:'Toggle theme'}).click();await expect(page.locator('.app.dark')).toBeVisible();
   await page.getByRole('button',{name:'Banks & scripts',exact:true}).click();await expect(page.getByRole('heading',{name:'Banks & scripts'})).toBeVisible();await shot('banks-and-scripts.png');
   await page.getByRole('button',{name:'Reports & AI',exact:true}).click();await expect(page.getByText('Actual provider charges',{exact:true})).toBeVisible();await expect(page.getByText('Unavailable').first()).toBeVisible();await shot('ai-usage-reporting.png');
   await page.getByRole('button',{name:'System health',exact:true}).click();await expect(page.getByRole('heading',{name:'System health'})).toBeVisible();await shot('system-health.png');
   await page.getByRole('button',{name:/Incidents/}).click();
   const row=page.locator('tr').filter({hasText:process.env.C17_INCIDENT||''}).first();await expect(row).toBeVisible({timeout:15000});await row.click();
   await expect(page.getByText('SIMULATED')).toBeVisible({timeout:15000});await expect(page.getByText(/PUBLISHED/)).toBeVisible();await expect(page.getByRole('tab',{name:'Summary'})).toBeVisible();await shot('incident-detail.png');
   await page.getByRole('tab',{name:'Investigation'}).click();await expect(page.getByText(/INVESTIGATION AGENT/i)).toBeVisible();await shot('investigation-and-historical-knowledge.png');
   await page.getByRole('tab',{name:'Evidence'}).click();await shot('evidence.png');
   await page.getByRole('tab',{name:'Historical Knowledge'}).click();await expect(page.getByText(/not confidence or a repair-success probability/)).toBeVisible();
   await expect(page.getByRole('heading',{name:'Prompt inclusion by model turn'})).toBeVisible();
   await expect(page.getByText('Included in prompt',{exact:false})).toHaveCount(2);
   await shot('historical-knowledge.png');
   await page.getByRole('tab',{name:'Validation'}).click();await expect(page.getByText(/validation/i).first()).toBeVisible();await shot('validation-results.png');
   await page.getByRole('tab',{name:'Timeline'}).click();await shot('incident-timeline.png');
   await page.getByRole('tab',{name:'Repair'}).click();await page.getByRole('button',{name:/Open candidate review/}).first().click();await expect(page.getByText(/Candidate patch/)).toBeVisible();
   await page.getByRole('button',{name:'Side by side'}).click();await expect(page.getByLabel('Side-by-side Java diff')).toBeVisible();await shot('repair-review-code-diff.png');await page.getByRole('button',{name:'Unified'}).click();
   await page.getByRole('button',{name:/Incidents/}).click();const still=page.locator('tr').filter({hasText:process.env.C17_INCIDENT||''}).first();await expect(still).toBeVisible({timeout:15000});await still.click();
   await page.getByRole('link',{name:'Markdown'}).waitFor();const md=page.waitForEvent('download');await page.getByRole('link',{name:'Markdown'}).click();const report=await md;expect(report.suggestedFilename()).toMatch(/\.md$/);await shot('published-incident.png');
 }
});
