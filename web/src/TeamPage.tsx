import {useState,type FormEvent} from 'react'
import {Copy,Plus,Users} from 'lucide-react'
import {api,post,useQuery} from './api'
import {Badge,Dialog,Empty,Failure,Loading,SectionTitle} from './components'
import {label,useLanguage} from './i18n'
import type {Profile,Role} from './types'

type Member={id:string;email:string;name:string;role:Role;active:boolean;version:number}
type Invitation={id:string;email:string;role:Role;expires_at:string;state:'PENDING'|'REVOKED'|'EXPIRED'|'ACCEPTED'}
type Created={token:string;expires_at:string}
const memberRoles=['DRIVER','DISPATCHER','ADMIN','FINANCE'] as const

function RoleOption({role}:{role:Role}) {
  const {l}=useLanguage()
  return <label className="field">{l('Rol','Роль')}<select name="role" defaultValue={role}>
    {memberRoles.map(value=><option value={value} key={value}>{label(value,l)}</option>)}</select>
  </label>
}

export function TeamPage({profile,revision,refresh}:{profile:Profile;revision:number;refresh:()=>void}) {
  const {l,locale}=useLanguage()
  const members=useQuery<{items:Member[]}>('/v1/members',revision)
  const invitations=useQuery<{items:Invitation[]}>('/v1/members/invitations',revision)
  const [dialog,setDialog]=useState<'invite'|Member|null>(null)
  const [revoke,setRevoke]=useState<Invitation|null>(null)
  const [issued,setIssued]=useState<Created>()
  const [copied,setCopied]=useState(false)
  const [busy,setBusy]=useState(false)
  const [error,setError]=useState<unknown>()
  const datetime=new Intl.DateTimeFormat(locale,{dateStyle:'short',timeStyle:'short',timeZone:profile.timezone})
  const invitationUrl=issued?new URL(location.pathname+'#invite='+issued.token,location.origin).href:''

  function close() {
    if(busy)return
    setDialog(null);setRevoke(null);setIssued(undefined);setCopied(false);setError(undefined)
  }

  async function save(event:FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if(!dialog)return
    const form=new FormData(event.currentTarget)
    setBusy(true);setError(undefined)
    try{
      if(dialog==='invite'){
        setIssued(await post<Created>('/v1/members/invitations',{email:form.get('email'),role:form.get('role')}))
      }else{
        await api('/v1/members/'+dialog.id,{method:'PATCH',headers:{'Content-Type':'application/json','If-Match':String(dialog.version)},
          body:JSON.stringify({role:form.get('role'),active:form.has('active')})})
        setDialog(null)
      }
      refresh()
    }catch(error){setError(error)}finally{setBusy(false)}
  }

  async function withdraw() {
    if(!revoke)return
    setBusy(true);setError(undefined)
    try{await api('/v1/members/invitations/'+revoke.id,{method:'DELETE'});setRevoke(null);refresh()}
    catch(error){setError(error)}finally{setBusy(false)}
  }

  async function copy() {
    setError(undefined)
    try{await navigator.clipboard.writeText(invitationUrl);setCopied(true)}
    catch{setCopied(false);setError(new Error('CLIPBOARD_UNAVAILABLE'))}
  }

  return <div className="stack">
    <Failure error={members.error||invitations.error||(!dialog&&!revoke&&error)}/>
    <section className="panel">
      <SectionTitle title={l('Membrii firmei','Сотрудники компании')}>
        <button className="button primary" onClick={()=>{setError(undefined);setDialog('invite')}}>
          <Plus size={17}/>{l('Invită un membru','Пригласить сотрудника')}
        </button>
      </SectionTitle>
      {members.data?<ul className="plain-list team-list">{members.data.items.map(member=><li key={member.id}>
        <span className="vehicle-icon"><Users size={18}/></span>
        <span className="team-identity"><strong>{member.name}</strong><small>{member.email}</small></span>
        <span className="team-role">{label(member.role,l)}</span>
        <Badge value={member.active?'TEAM_ACTIVE':'TEAM_INACTIVE'}/>
        {member.role!=='OWNER'&&<button className="text-button" onClick={()=>{setError(undefined);setDialog(member)}}>
          {l('Editează accesul','Изменить доступ')}
        </button>}
      </li>)}</ul>:members.loading&&<Loading/>}
    </section>
    <section className="panel">
      <SectionTitle title={l('Invitații recente','Последние приглашения')}/>
      {invitations.loading&&!invitations.data?<Loading/>:invitations.data?.items.length?
        <ul className="plain-list team-invitations">{invitations.data.items.map(invite=><li key={invite.id}>
          <span className="team-identity"><strong>{invite.email}</strong><small>{label(invite.role,l)}</small></span>
          <Badge value={'INVITE_'+invite.state}/>
          {invite.state==='PENDING'&&<>
            <span>{l('Expiră','Истекает')} {datetime.format(new Date(invite.expires_at))}</span>
            <button className="text-button" onClick={()=>{setError(undefined);setRevoke(invite)}}>
              {l('Revocă invitația','Отозвать приглашение')}
            </button>
          </>}
        </li>)}</ul>:<Empty>{l('Invită un membru pentru a-i acorda acces la firmă.',
          'Пригласите сотрудника, чтобы дать ему доступ к компании.')}</Empty>}
    </section>
    {dialog&&<Dialog title={issued?l('Invitație creată','Приглашение создано'):dialog==='invite'?
      l('Invită un membru','Пригласить сотрудника'):l('Accesul membrului','Доступ сотрудника')} onClose={close}>
      <Failure error={error}/>
      {issued?<div className="stack compact-stack">
        <p>{l('Trimite linkul persoanei invitate.','Отправьте ссылку приглашённому сотруднику.')}</p>
        <label className="field">{l('Link de invitație','Ссылка приглашения')}
          <input value={invitationUrl} readOnly onFocus={event=>event.currentTarget.select()}/>
        </label>
        <small>{l('Expiră','Истекает')} {datetime.format(new Date(issued.expires_at))}</small>
        <div className="form-actions"><button className="button primary" type="button" onClick={()=>void copy()}>
          <Copy size={16}/>{l('Copiază linkul','Копировать ссылку')}</button></div>
        {copied&&<span className="small-label" role="status">{l('Link copiat','Ссылка скопирована')}</span>}
      </div>:
      <form className="stack compact-stack" onSubmit={event=>void save(event)}>
        {dialog==='invite'?<label className="field">{l('E-mail','Эл. почта')}
          <input name="email" type="email" maxLength={180} required/></label>:<p>{dialog.name} · {dialog.email}</p>}
        <RoleOption role={dialog==='invite'?'DRIVER':dialog.role}/>
        {dialog!=='invite'&&<>
          <label className="check"><input type="checkbox" name="active" defaultChecked={dialog.active}/>
            {l('Acces la firmă','Доступ к компании')}</label>
          <small>{l('După modificare, membrul trebuie să se autentifice din nou pentru această firmă.',
            'После изменения сотруднику потребуется снова войти в эту компанию.')}</small>
        </>}
        <div className="form-actions"><button className="button primary" disabled={busy}>{dialog==='invite'?
          l('Creează invitația','Создать приглашение'):l('Salvează accesul','Сохранить доступ')}</button></div>
      </form>}
    </Dialog>}
    {revoke&&<Dialog title={l('Revocă invitația','Отозвать приглашение')} onClose={close}>
      <Failure error={error}/><p>{l('Linkul de invitație va fi dezactivat pentru','Ссылка приглашения будет отключена для')} {revoke.email}.</p>
      <div className="form-actions"><button className="button secondary" disabled={busy} onClick={()=>void withdraw()}>
        {l('Confirmă revocarea','Подтвердить отзыв')}
      </button></div>
    </Dialog>}
  </div>
}
