const {test} = require("node:test");
const assert = require("node:assert/strict");
const load = require("./helpers/load-typescript.cjs")({
  "@/utils/auth/mobile-cors": {},
  "@/utils/rate-limit": {checkAdminSignupLimit: async () => true},
});
const route = load("src/app/api/auth/admin-signup/route.ts");

test("signup proxy exposes only id/name and requires exactly one site except for global HQ applications", async t => {
  const posted = [];
  t.mock.method(global, "fetch", async (url, init) => {
    if (url.endsWith("/admin-signup/sites")) {
      return Response.json({sites:[{id:"12", name:"서울", site_code:"internal", address:"private"}]});
    }
    assert.ok(url.endsWith("/admin-signup"));
    posted.push(JSON.parse(init.body));
    return Response.json({accountStatus:"PENDING", approvalRequired:true}, {status:202});
  });
  assert.deepEqual(await (await route.GET()).json(), {sites:[{id:"12",name:"서울"}]});
  const submit = values => route.POST(new Request("https://fixture.invalid/api/auth/admin-signup", {
    method:"POST", headers:{"x-xsrf-token":"fixture"},
    body:JSON.stringify({email:"site@seowonenc.co.kr", password:"test-only-password",
      display_name:"ADMIN", site_id:"12", site_role:"VIEWER", ...values}),
  }));
  for (const bad of [{site_role:"ROOT"}, {site_role:"HQ_ADMIN"}, {site_role:"WORKER"},
    {role:"ROOT"}, {site_ids:[12,13]}, {site_id:"-1"}, {site_id:["12"]}, {site_id:""}]) {
    assert.equal((await submit(bad)).status, 400);
  }
  assert.equal(posted.length, 0);
  for (const role of ["SITE_ADMIN","SAFETY_MANAGER","VIEWER"]) {
    assert.equal((await submit({site_role:role})).status, 202);
    assert.equal(posted.at(-1).site_role, role);
    assert.equal(posted.at(-1).site_id, "12");
  }
  assert.equal((await submit({site_role:"HQ_ADMIN",site_id:undefined})).status, 202);
  assert.equal(posted.at(-1).site_role, "HQ_ADMIN");
  assert.equal("site_id" in posted.at(-1), false);
});
