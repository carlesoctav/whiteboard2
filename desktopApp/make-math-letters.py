"""Makes src/main/resources/fonts/2SigmaMathLetters.otf, see ui/ItemHtml.kt. Run it here, with fonttools installed."""
from fontTools.ttLib import TTFont
from fontTools import subset
A='../androidApp/src/main/assets/items/fonts/NewCMMath-Regular.otf'
f=TTFont(A); best=f.getBestCmap(); letters=[c for c in range(0x1D400,0x1D800) if c in best]
o=subset.Options(); o.layout_features=[]; o.drop_tables+=['MATH','GSUB','GPOS','GDEF']; o.name_IDs=['*']; o.notdef_outline=True; o.hinting=False
s=subset.Subsetter(o); s.populate(unicodes=letters); s.subset(f)
g=f.getBestCmap(); B=0xE400
from fontTools.ttLib.tables._c_m_a_p import CmapSubtable
t=CmapSubtable.newSubtable(4); t.platformID,t.platEncID,t.language=3,1,0
t.cmap={c-0x1D400+B:g[c] for c in letters}
f['cmap'].tables=[t]
N='2Sigma Math Letters'
for n in f['name'].names:
    if n.nameID in (1,4,16): n.string=N
    if n.nameID==6: n.string='2SigmaMathLetters'
    if n.nameID==3: n.string=N+' 1'
c=f['CFF '].cff; c.fontNames=['2SigmaMathLetters']; td=c.topDictIndex[0]; td.FamilyName=N; td.FullName=N
