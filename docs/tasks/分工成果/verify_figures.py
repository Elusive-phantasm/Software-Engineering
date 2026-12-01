import xml.etree.ElementTree as ET

files = {
    '图3-1 用例图': 'docs/tasks/分工成果/功能/用例图/用例图-V2.2.drawio',
    '图6-1 概念类图': 'docs/tasks/分工成果/数据与权限/01_UML类图/校园二手交易平台_UML概念类图-V2.2.drawio',
    '图7-1 商品状态机': 'docs/tasks/分工成果/规则与状态/SM-01-商品状态图-V2.2.drawio',
    '图7-2 认证状态机': 'docs/tasks/分工成果/规则与状态/SM-02-学生认证状态图-V2.2.drawio',
}
BAD = ['退货', '管理员审批', '已免责', '计违约', '待判定', '捐赠', '回收', '借用', '已预订']

for name, f in files.items():
    root = ET.parse(f).getroot()
    cells = list(root.iter('mxCell'))
    v = sum(1 for c in cells if c.get('vertex') == '1')
    e = sum(1 for c in cells if c.get('edge') == '1')
    txt = ' '.join((c.get('value') or '') for c in cells)
    bad = [w for w in BAD if w in txt]
    status = bad if bad else '无'
    print(f'{name:16s} vertex={v:2d} edge={e:2d}  污染词={status}')

# 图 7-1 must contain every ST id
root = ET.parse(files['图7-1 商品状态机']).getroot()
txt = ' '.join((c.get('value') or '') for c in root.iter('mxCell'))
missing = [f'ST-{i:02d}' for i in range(1, 14) if f'ST-{i:02d}' not in txt]
print('图7-1 缺失 ST:', missing if missing else '无')

# 图 7-2 must contain AT-01..AT-08
root = ET.parse(files['图7-2 认证状态机']).getroot()
txt = ' '.join((c.get('value') or '') for c in root.iter('mxCell'))
missing = [f'AT-{i:02d}' for i in range(1, 9) if f'AT-{i:02d}' not in txt]
print('图7-2 缺失 AT:', missing if missing else '无')

# 图 6-1 must have all 13 entities
root = ET.parse(files['图6-1 概念类图']).getroot()
ids = {c.get('id') for c in root.iter('mxCell') if (c.get('id') or '').startswith('c_')}
print('图6-1 实体数:', len(ids), sorted(ids))

# 图 3-1 must still have 24 use cases
root = ET.parse(files['图3-1 用例图']).getroot()
uc = [c.get('id') for c in root.iter('mxCell')
      if (c.get('id') or '').startswith('uc') and c.get('vertex') == '1']
print('图3-1 用例数:', len(uc))
