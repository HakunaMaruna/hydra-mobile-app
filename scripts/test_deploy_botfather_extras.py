#!/usr/bin/env python3
"""Тесты вспомогательной логики выкладки BotFather (без сети и прода).

Проверяем ровно то, что легко сломать и больно на проде:
  * аддитивный merge записи botfather в catalog.json не трогает чужие записи
    (weather_app, max_web, currency_app, xytor_vps, bridge) и идемпотентен;
  * при существующей записи botfather ничего не меняется;
  * запись botfather ссылается только на файлы, которые кладёт extras.

Запуск: python3 scripts/test_deploy_botfather_extras.py
"""
import json
import os
import subprocess
import sys
import tempfile
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
EXTRAS = os.path.join(ROOT, "server-admin", "tools", "package_botfather_extras.sh")
REMOTE = os.path.join(ROOT, "server-admin", "tools", "deploy_botfather_remote.sh")

# Тот же merge, что в deploy_botfather_remote.sh (блок 2/5, ветка DRY_RUN=0).
MERGE_SNIPPET = r"""
import json, os, sys, tempfile
prod_path, repo_path = sys.argv[1], sys.argv[2]
with open(prod_path, encoding='utf-8') as f:
    prod = json.load(f)
apps = prod.setdefault('apps', [])
if any(isinstance(a, dict) and a.get('id') == 'botfather' for a in apps):
    print('botfather уже есть в прод-catalog.json — оставляем как есть')
else:
    repo = json.load(open(repo_path, encoding='utf-8'))
    bf = next(a for a in repo.get('apps', []) if a.get('id') == 'botfather')
    apps.append(bf)
    fd, tmp = tempfile.mkstemp(dir=os.path.dirname(prod_path), prefix='.catalog-', suffix='.tmp')
    with os.fdopen(fd, 'w', encoding='utf-8') as f:
        json.dump(prod, f, ensure_ascii=False, indent=2)
        f.write('\n')
    os.chmod(tmp, 0o644)
    os.replace(tmp, prod_path)
    print('добавлена запись botfather; apps =', [a.get('id') for a in apps])
"""

PROD_IDS = ["weather_app", "max_web", "currency_app", "xytor_vps", "bridge"]


def _prod_catalog(apps=None):
    apps = apps if apps is not None else [{"id": i, "title": i.upper()} for i in PROD_IDS]
    return {"apps": apps}


class MergeCatalogTest(unittest.TestCase):
    def _merge(self, prod, repo):
        with tempfile.TemporaryDirectory() as td:
            pp = os.path.join(td, "catalog.json")
            rp = os.path.join(td, "repo-catalog.json")
            with open(pp, "w", encoding="utf-8") as f:
                json.dump(prod, f, ensure_ascii=False, indent=2)
            with open(rp, "w", encoding="utf-8") as f:
                json.dump(repo, f, ensure_ascii=False)
            res = subprocess.run([sys.executable, "-c", MERGE_SNIPPET, pp, rp],
                                 capture_output=True, text=True, check=True)
            with open(pp, encoding="utf-8") as f:
                return json.load(f), res.stdout

    def test_additive_keeps_prod_entries(self):
        before = _prod_catalog()
        repo = {"apps": [{"id": "botfather", "title": "BotFather"},
                         {"id": "weather_app", "title": "REPO-OVERWRITE"}]}
        out, log = self._merge(before, repo)
        ids = [a["id"] for a in out["apps"]]
        self.assertEqual(ids, PROD_IDS + ["botfather"])
        # Чужие записи не перезаписаны репо-версией.
        self.assertEqual(out["apps"][1]["title"], "MAX_WEB")

    def test_idempotent(self):
        repo = {"apps": [{"id": "botfather", "title": "BotFather"}]}
        once, _ = self._merge(_prod_catalog(), repo)
        twice, log = self._merge(once, repo)
        self.assertEqual(once, twice)
        self.assertIn("уже есть", log)

    def test_existing_botfather_not_touched(self):
        apps = [{"id": i, "title": i} for i in PROD_IDS] + [{"id": "botfather", "title": "OLD"}]
        out, _ = self._merge(_prod_catalog(apps), {"apps": [{"id": "botfather", "title": "NEW"}]})
        self.assertEqual(out["apps"][-1]["title"], "OLD")


class ExtrasPackagingTest(unittest.TestCase):
    def test_package_extras(self):
        with tempfile.TemporaryDirectory() as td:
            tgz = os.path.join(td, "extras.tgz")
            subprocess.run(["bash", EXTRAS, tgz], check=True, capture_output=True)
            names = subprocess.run(["tar", "-tzf", tgz], capture_output=True, text=True,
                                   check=True).stdout.split()
            for need in ("botfather/index.html", "botfather/shot1.png",
                         "botfather/shot2.png", "botfather/shot3.png",
                         "catalog.json", "botfather.py"):
                self.assertTrue(any(n.endswith(need) for n in names), need)
            # Закладка botfather ссылается на файлы extras.
            subprocess.run(["tar", "-xzf", tgz, "-C", td], check=True)
            with open(os.path.join(td, "catalog.json"), encoding="utf-8") as f:
                repo = json.load(f)
            bf = next(a for a in repo["apps"] if a.get("id") == "botfather")
            for url in bf.get("screenshots") or []:
                name = url.rsplit("/", 1)[1]
                self.assertTrue(os.path.isfile(os.path.join(td, "botfather", name)), name)

    def test_remote_script_has_safety_bits(self):
        with open(REMOTE, encoding="utf-8") as f:
            text = f.read()
        # Откат обязан восстановить Caddyfile и убрать mini app, которой до
        # выкладки не было (rsync с бэкапом без неё её не удалит).
        self.assertIn("rm -rf \"$TARGET_DIR/landing/miniapps/botfather\"", text)
        self.assertIn("caddy validate", text)
        self.assertIn("caddy reload", text)
        # DRY-RUN — режим по умолчанию.
        self.assertIn('DRY_RUN="${DRY_RUN:-1}"', text)


if __name__ == "__main__":
    unittest.main(verbosity=2)
