export default function WorkspaceHeader({ chat, navigate }) {
  return <header className="mast"><div className="header-inner">
    <button type="button" className="brand" onClick={() => navigate(false)} aria-label="VideoTrace 工作台">
      <span className="brand-mark" aria-hidden="true"><i/><i/><i/></span>VideoTrace
    </button>
    <nav aria-label="主导航">
      <button aria-current={!chat ? 'page' : undefined} onClick={() => navigate(false)}>视频工作台</button>
      <button aria-current={chat ? 'page' : undefined} onClick={() => navigate(true)}>视频问答</button>
    </nav>
    <span className="local-space"><i aria-hidden="true"/>本地工作区</span>
  </div></header>
}
