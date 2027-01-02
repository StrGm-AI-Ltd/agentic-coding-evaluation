# ACE v2

ACE, the Agentic Coding Evaluation, measures how well a coding agent and a model solve real coding tasks, and what
the work costs. Version 2 is a rewrite, built model first: the user stories, then the domain model, then each API, then
the code.

ACE v2 is built on this branch, `v2`. The `main` branch keeps ACE v0.x, which production runs, and takes only
fixes.

## Where the design lives

- [ACE v2 User Stories][stories]: the stories for each type of user, and the milestones.
- [ACE v2 Domain Model][model]: the terms, entities, contracts and invariants. It's M1's design document.
- [ACE Decisions][decisions]: each decision that changed ACE's design, direction or goals, with its id, date and reason.

M1, the walking skeleton, runs one coding task from start to score, on a developer's machine and in CI. It uses three
parts with repositories of their own:
- [coding-agent](https://github.com/StrGm-AI-Ltd/coding-agent), the agent and its contract;
- [agent-sandbox](https://github.com/StrGm-AI-Ltd/agent-sandbox), the sandbox and its API;
- [code-checks](https://github.com/StrGm-AI-Ltd/code-checks), the checks and scoring.

## Building

```sh
./gradlew build
```

The build needs Java 21. It has no module yet. CI runs the same command on every pull request and on each push to
`v2`.

## License

ACE is source-available under [the Prosperity Public License 3.0.0](LICENSE.md). It isn't open source.

- **Free for noncommercial use:** personal research, study, hobby projects and amateur pursuits, and use by charities,
  educational institutions, public research organizations and government institutions, as the license lists them.
- **A thirty-day trial for commercial use:** one trial per company, for all its personnel.
- **After the trial, commercial use needs a commercial license:** see [strgm-ai.com](https://strgm-ai.com).

Versions up to and including commit [`95b3b1e`][apache] on `main` were released under the Apache License 2.0.
That licence still applies to copies of them.

Third-party files keep their own licenses. Gradle's wrapper (`gradlew`, `gradlew.bat` and `gradle/wrapper/`) is
under the Apache License 2.0, and each dependency is under its own license.

[stories]: https://github.com/StrGm-AI-Ltd/agentic-coding-evaluation/wiki/ACE-v2-User-Stories
[model]: https://github.com/StrGm-AI-Ltd/agentic-coding-evaluation/wiki/ACE-v2-Domain-Model
[decisions]: https://github.com/StrGm-AI-Ltd/agentic-coding-evaluation/wiki/ACE-Decisions
[apache]: https://github.com/StrGm-AI-Ltd/agentic-coding-evaluation/commit/95b3b1e
