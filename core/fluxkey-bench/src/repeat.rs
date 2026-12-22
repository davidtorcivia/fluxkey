//! `eval --repeat`: the same names, jargon and misspellings, over and over.
//!
//! One simulated life goes through every phrase once per round, a few hours apart. Words the lexicon does
//! not know have to become easy to type; a misspelling that the user never notices has to stay corrected.
//! Every class is scored with learning off and on, for a user who leaves wrong words alone and for one
//! who deletes and retypes half of them.

use std::collections::HashMap;

use crate::eval::{engine, pct, run, Fix, Gates, Opts, Typist};
use crate::Rng;

const NAMES: &[&str] = &[
    "Anouk", "Siobhan", "Priyanka", "Kaia", "Matteus", "Xiomara", "Oisin", "Ngozi", "Yusra", "Tomasz",
    "Zofia", "Eilidh", "Monzo", "Lidl", "Deliveroo", "Strava", "Ryanair", "Peckham", "Okonkwo", "Marczak",
    "Bjarne", "Ikenna", "Wrexham", "Ocado", "Tesco", "Vinted", "Aoife", "Niamh", "Caoimhe", "Dalston",
];
const JARGON: &[&str] = &[
    "kubernetes", "postgres", "webhook", "terraform", "linter", "backlog", "sudo", "tokenizer", "regex",
    "kanban", "nginx", "localhost", "changelog", "async", "chatbot", "podman", "webpack", "github",
    "devops", "ansible", "refactor", "dockerfile", "fintech", "repo", "gradle", "figma", "biome",
    "middleware", "numpy", "wireframe",
];
/// Unknown words one letter away from a much commoner one, which every single slip leads back to.
const NEAR_KNOWN: &[&str] = &[
    "offsite", "parser", "kaya", "regen", "crate", "vape", "fanny", "tarmac", "lerp", "mypy", "yarrow",
    "oncall", "preprod", "kefir", "miso", "trello", "tofino", "pytest", "cron", "vlan", "redis", "jira",
    "slacked", "quill", "airtag", "smol", "wiki", "splunk", "zoomed", "bokeh",
];
/// `typed>meant`. Some are slips of the fingers, most are what people believe the spelling to be.
const MISSPELLINGS: &[&str] = &[
    "teh>the", "adn>and", "jsut>just", "thier>their", "wich>which", "becuase>because", "freind>friend",
    "untill>until", "truely>truly", "wierd>weird", "realy>really", "tommorow>tomorrow", "definately>definitely",
    "seperate>separate", "recieve>receive", "beleive>believe", "occured>occurred", "goverment>government",
    "calender>calendar", "enviroment>environment", "grammer>grammar", "gaurd>guard", "rythm>rhythm",
    "sieze>seize", "tounge>tongue", "vaccum>vacuum", "buisness>business", "finaly>finally",
    "probaly>probably", "remeber>remember", "shedule>schedule", "sucess>success", "usualy>usually",
    "suprise>surprise", "persue>pursue", "refered>referred", "familar>familiar", "garantee>guarantee",
    "libary>library", "milage>mileage", "collegue>colleague", "concious>conscious", "foriegn>foreign",
    "independant>independent", "neccessary>necessary", "noticable>noticeable", "recomend>recommend",
    "tendancy>tendency", "arguement>argument", "basicly>basically", "embarass>embarrass", "wellcome>welcome",
    "potatos>potatoes", "existance>existence", "knowlege>knowledge", "completly>completely",
    "immediatly>immediately", "interupt>interrupt", "dissapear>disappear", "restaraunt>restaurant",
];

const NAME_PHRASES: &[&str] = &["say hi to {}", "I was with {} yesterday", "{} is really good"];
const JARGON_PHRASES: &[&str] = &["we should look at the {} today", "using the {} is fine", "that is a {} problem"];
const MISSPELLED_PHRASES: &[&str] = &["I wrote {} in the email", "it was {} he said", "well {} then"];

const ROUNDS: usize = 16;
/// Uses (counted from 0) that are reported together.
const STAGES: [(&str, std::ops::Range<usize>); 4] =
    [("1st", 0..1), ("2nd", 1..2), ("3rd-5th", 2..5), ("6th on", 5..ROUNDS)];
const CLASSES: [&str; 5] = ["names", "jargon", "near a known word", "misspelled", "ordinary words"];
const ORDINARY: usize = CLASSES.len() - 1;

/// `(right, typed)` by class and stage.
type Score = [[(usize, usize); STAGES.len()]; CLASSES.len()];

fn stage(round: usize) -> usize {
    STAGES.iter().position(|(_, uses)| uses.contains(&round)).unwrap()
}

/// One life with the keyboard. Halfway through, the brain goes through a file.
fn live(o: &Opts, learning: bool, fix: Fix, seed: u64) -> (Score, HashMap<String, usize>) {
    let mut e = engine(o, learning);
    let mut class_of: HashMap<&str, usize> = HashMap::new();
    let mut phrases = Vec::new();
    for (class, words, frames) in [
        (0, NAMES, NAME_PHRASES),
        (1, JARGON, JARGON_PHRASES),
        (2, NEAR_KNOWN, JARGON_PHRASES),
        (3, MISSPELLINGS, MISSPELLED_PHRASES),
    ] {
        for (i, word) in o.pick(words).iter().enumerate() {
            let meant = word.split_once('>').map_or(*word, |(_, meant)| meant);
            let known = e.lexicon.lookup_alpha(&meant.to_ascii_lowercase()).is_some();
            if known == (class == 3) {
                class_of.insert(meant, class);
                phrases.push((*word, frames, i));
            }
        }
    }

    let mut score = Score::default();
    let mut wrong: HashMap<String, usize> = HashMap::new();
    let mut rng = Rng(seed ^ 0xD1CE);
    for round in 0..ROUNDS {
        if round == ROUNDS / 2 {
            e.flush_pending_observation();
            let brain = e.save_brain_bytes();
            e = engine(o, learning);
            e.load_brain_bytes(&brain).expect("own brain loads");
        }
        for i in (1..phrases.len()).rev() {
            phrases.swap(i, rng.next_u32() as usize % (i + 1));
        }
        let sentences: Vec<String> =
            phrases.iter().map(|(w, frames, i)| frames[(i + round) % frames.len()].replace("{}", w)).collect();
        let who = Typist { fix, pause_ms: 5 * 60_000, ..o.typist(seed + 1000 * round as u64) };
        run(&mut e, &sentences, &who, |want, hit| {
            let class = class_of.get(want).copied().unwrap_or(ORDINARY);
            let s = &mut score[class][stage(round)];
            s.0 += hit as usize;
            s.1 += 1;
            if class != ORDINARY && !hit && round >= STAGES[2].1.start {
                *wrong.entry(want.to_string()).or_default() += 1;
            }
        });
    }
    (score, wrong)
}

pub fn main(o: &Opts) {
    println!("the same phrases {ROUNDS} times, noise x{}, {} seeds", o.noise, o.seeds);
    let mut gates = Gates::default();
    for (who, fix) in [("leaves mistakes", Fix::Nothing), ("retypes half of the mistakes", Fix::Retype(0.5))] {
        let mut scores = [Score::default(); 2];
        let mut wrong = [HashMap::new(), HashMap::new()];
        std::thread::scope(|s| {
            let lives: Vec<_> = (1..=o.seeds)
                .flat_map(|seed| [(0, seed), (1, seed)])
                .map(|(on, seed)| (on, s.spawn(move || live(o, on == 1, fix, seed))))
                .collect();
            for (on, life) in lives {
                let (score, misses) = life.join().expect("eval thread");
                for (sum, one) in scores[on].iter_mut().flatten().zip(score.iter().flatten()) {
                    sum.0 += one.0;
                    sum.1 += one.1;
                }
                for (w, n) in misses {
                    *wrong[on].entry(w).or_insert(0usize) += n;
                }
            }
        });
        println!("user who {who}: right with learning off > on, by how often the word was typed");
        let of = |on: usize, class: usize, stages: std::ops::Range<usize>| {
            let (hit, n) = scores[on][class][stages].iter().fold((0, 0), |a, b| (a.0 + b.0, a.1 + b.1));
            pct(hit, n)
        };
        for (class, name) in CLASSES.iter().enumerate() {
            let cols: Vec<String> = STAGES
                .iter()
                .enumerate()
                .map(|(i, (label, _))| {
                    format!("{label} {:5.1} > {:5.1}", of(0, class, i..i + 1), of(1, class, i..i + 1))
                })
                .collect();
            println!("  {name:<18} {}", cols.join("   "));
        }
        if o.misses > 0 {
            let mut worst: Vec<_> = wrong[1]
                .iter()
                .map(|(w, &on)| (on as i64 - wrong[0].get(w).copied().unwrap_or(0) as i64, w, on))
                .collect();
            worst.sort_by(|a, b| b.cmp(a));
            for (more, word, on) in worst.iter().take(o.misses) {
                println!("    {word}: wrong {on} times from the 3rd use on, {more:+} because of learning");
            }
        }
        for (class, name) in CLASSES.iter().enumerate() {
            if let Some(m) = o.max_learning_loss {
                let loss = of(0, class, 0..STAGES.len()) - of(1, class, 0..STAGES.len());
                gates.check(&format!("accuracy lost by learning, {name}, user who {who}"), loss, loss <= m, m);
            }
            if let Some(m) = o.min_new_words.filter(|_| class < 3 && fix != Fix::Nothing) {
                let settled = of(1, class, 2..STAGES.len());
                gates.check(&format!("{name} right from the 3rd use on"), settled, settled >= m, m);
            }
        }
    }
    gates.finish();
}
