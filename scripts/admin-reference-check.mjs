import {Linter} from 'eslint';
import globals from 'globals';
import {readFileSync} from 'node:fs';
import {execFileSync} from 'node:child_process';
const revision=process.argv[2];
if(revision&&!/^[a-f0-9]{7,40}$/.test(revision))throw Error('Use an immutable commit hash');
const read=path=>revision?execFileSync('git',['show',`${revision}:${path}`],{encoding:'utf8'}):readFileSync(path,'utf8');
const html=read('src/main/resources/admin/index.html');
const names=[...html.matchAll(/<script\b[^>]*\bsrc="\/admin\/([a-z-]+\.js)(?:\?[^"]*)?"[^>]*><\/script>/g)].map(m=>m[1]);
if(!names.length||new Set(names).size!==names.length)throw Error('Missing or duplicated Admin script imports');
let code='',locations=[];
for(const name of names){const source=read('src/main/resources/admin/'+name);locations.push({name,line:code.split('\n').length});code+=source+'\n';}
const findings=new Linter().verify(code,{languageOptions:{ecmaVersion:2024,sourceType:'script',globals:globals.browser},rules:{'no-undef':'error','no-redeclare':'error','no-unreachable':'error','valid-typeof':'error'}});
for(const m of findings){const loc=locations.findLast(x=>x.line<=m.line);console.error(`${loc?.name}:${m.line-(loc?.line??1)+1}:${m.column} ${m.ruleId??'parse'} ${m.message}`);}
if(findings.length)process.exitCode=1;
else console.log(`PASS: ${names.length} imported classic scripts checked together; no undefined references, redeclarations or unreachable statements`);
