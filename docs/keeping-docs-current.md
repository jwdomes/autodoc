# Keeping flow docs current without burdening devs

autodoc writes the flow docs (under the app's docs folder, `docs/` below) every time the scenario
tests run. By default devs commit those docs in their own PRs, and CI fails on stale docs with
`-Pautodoc.docs.verify=true`. This guide gives four ways to have the Harness pipeline keep the
docs current instead.

What stays with devs: the scenario JSON files and `@FlowStep` annotations. These are the tests the
docs are generated from, so no pipeline can write them.

## Choosing

| Option | Devs touch docs? | Docs in PR review? | Needs |
| --- | --- | --- | --- |
| 1. Bot commits to `main` after merge | No | No | Bot allowed to push to `main` |
| 2. Bot commits to the PR branch | No | Yes | Bot allowed to push to PR branches |
| 3. Scheduled docs PR | No | In their own PR | Nothing special |
| 4. Docs published outside git | No | No | Somewhere to publish |

**Recommended:** option 1 if the bot can bypass branch protection on `main`. Otherwise option 3.

Whichever you pick, **remove `-Pautodoc.docs.verify=true` from the PR pipeline**, or every PR that
changes a flow fails. To keep a warning, see "Add-on" at the end.

## Before you start

- **A bot account and token.** Harness build containers have no git credentials, so the push needs
  a token. Store it as a Harness secret, here `autodoc_bot_token`, with write access to the repo.
- **A loop guard.** The bot's push triggers the pipeline again. Each option below shows how to skip
  the bot's own commits.
- **Shell.** The steps use `shell: Bash`, as in `templates/harness/autodoc-publish.yaml`.

Replace `<ghe-host>`, `<org>` and `<repo>` with your GitHub Enterprise host and repository. In a
multi-module build the docs are under `<app>/docs`: use that path wherever the snippets say `docs/`.

## Option 1: bot commits to `main` after merge

A push trigger on `main` builds the app. If the docs changed, the pipeline commits them.

Add this step after the build step of the pipeline that runs on `main`:

```yaml
- step:
    type: Run
    name: Commit flow docs
    identifier: commit_flow_docs
    spec:
      connectorRef: <your_docker_connector>
      image: eclipse-temurin:21-jdk
      shell: Bash
      command: |
        if git diff --quiet -- docs/ && [ -z "$(git ls-files --others --exclude-standard -- docs/)" ]; then
          echo "Flow docs are current"
          exit 0
        fi
        git config user.name "autodoc-bot"
        git config user.email "autodoc-bot@<your-domain>"
        git add docs/
        git commit -m "Regenerate flow docs [skip ci]"
        git push "https://x-access-token:<+secrets.getValue("autodoc_bot_token")>@<ghe-host>/<org>/<repo>.git" HEAD:main
```

- **The `git ls-files` check** catches docs for new scenarios, which `git diff` alone misses.
- **Loop guard:** add a payload condition to the push trigger, so the bot's push doesn't start
  another run:

  ```yaml
  payloadConditions:
    - key: <+trigger.payload.pusher.name>
      operator: NotEquals
      value: autodoc-bot
  ```

- **Branch protection:** if `main` requires PRs or reviews, allow the bot account to bypass it.
  If your org won't allow that, use option 3.
- **Race:** if another merge lands while the build runs, the push is rejected. The next merge's run
  picks the docs up, so it's safe to let the step fail. To retry instead, run
  `git pull --rebase origin main` before `git push`.

## Option 2: bot commits to the PR branch

The same step, run by the PR pipeline, pushes to the PR's branch instead of `main`:

```bash
git push "https://x-access-token:<+secrets.getValue("autodoc_bot_token")>@<ghe-host>/<org>/<repo>.git" HEAD:<+trigger.sourceBranch>
```

- **Plus:** reviewers see the changed diagrams in the PR, which often shows the flow change more
  clearly than the code.
- **Catch:** the dev must pull before pushing again, because the bot added a commit to their branch.
- **Forks:** PRs from forks can't be pushed to. Skip the step for them.
- **Loop guard:** the same payload condition as option 1, on the PR trigger. For pull-request
  events the key is `<+trigger.payload.sender.login>`.

## Option 3: scheduled docs PR

A cron trigger, for example nightly, builds `main`. If the docs changed, the pipeline pushes a
branch and opens a PR. Anyone can merge it.

```yaml
- step:
    type: Run
    name: Open docs PR
    identifier: open_docs_pr
    spec:
      connectorRef: <your_docker_connector>
      image: eclipse-temurin:21-jdk
      shell: Bash
      command: |
        if git diff --quiet -- docs/ && [ -z "$(git ls-files --others --exclude-standard -- docs/)" ]; then
          echo "Flow docs are current"
          exit 0
        fi
        TOKEN='<+secrets.getValue("autodoc_bot_token")>'
        BRANCH="autodoc/docs-refresh"
        git config user.name "autodoc-bot"
        git config user.email "autodoc-bot@<your-domain>"
        git checkout -B "$BRANCH"
        git add docs/
        git commit -m "Regenerate flow docs"
        git push --force "https://x-access-token:$TOKEN@<ghe-host>/<org>/<repo>.git" "$BRANCH"
        # 422 means the PR is already open: the force push above has updated it
        curl -s -o /dev/null -w "%{http_code}\n" -X POST \
          -H "Authorization: Bearer $TOKEN" -H "Accept: application/vnd.github+json" \
          "https://<ghe-host>/api/v3/repos/<org>/<repo>/pulls" \
          -d '{"title":"Regenerate flow docs","head":"autodoc/docs-refresh","base":"main",
               "body":"Flow docs regenerated from the scenario tests on main."}'
```

- **One branch, reused.** Each run force-pushes the same branch, so at most one docs PR is open.
- **No loop guard needed.** The cron trigger doesn't fire on pushes.
- **Catch:** the docs lag `main` by up to one schedule period.

## Option 4: publish the docs outside git

Stop committing the docs. The pipeline on `main` builds them and publishes the docs folder
somewhere readers go: Confluence, an S3 static site, or the build's artifacts.

- **Plus:** no doc commits and no bot permissions.
- **Catch:** no doc diffs in review, and the docs aren't next to the code.
- Add the docs folder to `.gitignore`, and delete the committed copy once.

## Add-on: a non-blocking warning on PRs

With options 1, 3 and 4, a PR can still show that it changes flows. Keep the verify build in the
PR pipeline, but ignore its failure:

```yaml
- step:
    type: Run
    name: Flow docs check
    identifier: flow_docs_check
    spec:
      connectorRef: <your_docker_connector>
      image: eclipse-temurin:21-jdk
      shell: Bash
      command: ./gradlew test -Pautodoc.docs.verify=true
    failureStrategies:
      - onFailure:
          errors:
            - AllErrors
          action:
            type: Ignore
```

The step shows as failed in the run, with the changed docs in its log, but the PR can merge.
Scenario failures still fail the PR through the normal build step.

## Not yet tested

These snippets follow the conventions in `templates/harness/autodoc-publish.yaml`, but none has
run in Harness yet. Check these in the first run:

- The payload keys in the loop guard (`pusher.name`, `sender.login`).
- The bot's bypass of branch protection.
- `<+trigger.sourceBranch>` in your trigger type.
