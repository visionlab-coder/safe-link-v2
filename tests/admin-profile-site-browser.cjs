// Actual setup React page against loopback-only fixtures; no real accounts or API writes.
const fs=require('node:fs'),path=require('node:path'),http=require('node:http'),assert=require('node:assert/strict');
const {once}=require('node:events'),esbuild=require('esbuild'),{chromium}=require('playwright-core');
const root=process.env.SQLINK_PROFILE_SOURCE || path.resolve(__dirname,'..');
(async()=>{
  const fixtureNav=`const params=new URLSearchParams(location.search);const router={push:p=>{window.qaRoute=p}};
    export const useSearchParams=()=>params;export const useRouter=()=>router;export const usePathname=()=>location.pathname;`;
  const js=(await esbuild.build({stdin:{contents:`import React from 'react';import {createRoot} from 'react-dom/client';
    import Page from './src/app/auth/setup/page';createRoot(document.getElementById('root')).render(<Page/>);`,resolveDir:root,loader:'tsx'},
    bundle:true,jsx:'automatic',write:false,platform:'browser',define:{'process.env.NODE_ENV':'"production"', 'process.env':'{}'},
    plugins:[{name:'loopback-navigation',setup(b){
      b.onResolve({filter:/^next\/navigation$/},()=>({path:'nav',namespace:'fixture'}));
      b.onResolve({filter:/^@\/hooks\/useNativeBackStep$/},()=>({path:'back',namespace:'fixture'}));
      b.onLoad({filter:/.*/,namespace:'fixture'},a=>({contents:a.path==='nav'?fixtureNav:'export const useNativeBackStep=()=>{};'}));
    }}]})).outputFiles[0].contents;
  let mode='SITE_ADMIN',sent=[],adminSite=177,empty=false;
  function user(){
    return {id:9002,displayName:'QA ADMIN',roles:[mode],
      siteIds:[adminSite],profileDetails:{title:'대리',activeSiteId:adminSite===177?null:adminSite}};
  }
  const server=http.createServer((req,res)=>{
    const p=new URL(req.url,'http://127.0.0.1').pathname;
    const json=x=>{res.writeHead(200,{'Content-Type':'application/json'});res.end(JSON.stringify(x));};
    if(p==='/ui.js'){res.writeHead(200,{'Content-Type':'application/javascript'});return res.end(js);}
    if(p==='/api/auth/me')return setTimeout(()=>json(user()),100);
    if(req.url==='/api/sites/options?profile=1')return json({sites:empty?[]:[{id:'177',name:'청주'},{id:'188',name:'부산'}]});
    if(p==='/api/sites/options')return json({sites:[{id:'177',name:'1027테스트현장'}]});
    if(p==='/api/auth/setup-profile'){let body='';req.on('data',x=>body+=x);return req.on('end',()=>{sent.push(JSON.parse(body));json(user());});}
    if(p.startsWith('/api/')){res.writeHead(404);return res.end();}
    return res.end('<!doctype html><html><body><div id="root"></div><script src="/ui.js"></script></body></html>');
  });
  let browser;
  try{
    server.listen(0,'127.0.0.1');await once(server,'listening');const origin='http://127.0.0.1:'+server.address().port;
    browser=await chromium.launch({headless:true,executablePath:'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'});
    const context=await browser.newContext({viewport:{width:412,height:915}});
    await context.route('**/*',r=>new URL(r.request().url()).origin===origin?r.continue():r.abort());
    const page=await context.newPage(),errors=[];page.on('pageerror',e=>{errors.push(e.message);console.error(e.message);});
    page.setDefaultTimeout(6000);
    const openSites=async()=>{
      await page.goto(origin+'/auth/setup');
      await page.locator('.grid.grid-cols-2.gap-2').waitFor();
      await page.getByRole('checkbox').check();
      await page.getByRole('button',{name:'다음 →',exact:true}).click();
      await page.locator('#profile-site').waitFor();
    };
    for(const [role,setupRole] of [['SITE_ADMIN','site_manager'],['SAFETY_MANAGER','safety_officer'],['VIEWER','viewer']]){
      mode=role;adminSite=177;empty=role==='SITE_ADMIN';
      await openSites();
      if(empty){
        assert.equal(await page.locator('#profile-site').isDisabled(),true);
        assert.equal(await page.getByPlaceholder('현장 코드 또는 현장명').count(),0);
        empty=false;
        await page.getByRole('button',{name:'현장 목록 다시 불러오기'}).click();
      }
      await page.waitForFunction(()=>document.querySelector('#profile-site')?.value==='177');
      assert.deepEqual(await page.locator('#profile-site option:not([value=""])').allTextContents(),['부산','청주']);
      const count=sent.length;
      await page.locator('#profile-site').selectOption('188');
      await page.getByText(/저장하면 기존 현장/).waitFor();
      await page.getByRole('button',{name:'다음 →',exact:true}).click();
      await page.getByText(/· 부산/).waitFor();
      assert.equal(sent.length,count);
      await page.getByRole('button',{name:/저장|시작/}).click();
      await page.waitForURL('**/admin?lang=ko');
      assert.equal(sent.length,count+1);
      assert.equal(sent.at(-1).previous_site_id,'177');
      assert.equal(sent.at(-1).site_id,'188');
      assert.equal(sent.at(-1).site_code,'부산');
      assert.equal(sent.at(-1).setupRole,setupRole);
      adminSite=188;
      await openSites();
      await page.waitForFunction(()=>document.querySelector('#profile-site')?.value==='188');
    }
    console.log('PASS: three site roles, approved default, retry, sorted profile options, save and reopen');
    assert.deepEqual(errors,[]);
  }finally{await browser?.close();server.closeAllConnections();server.close();}
})().catch(e=>{console.error(e);process.exitCode=1;});
