"use client";

import { useState } from "react";
import Link from "next/link";
import Navbar from "@/components/Navbar";
import SearchModal from "@/components/SearchModal";
import CodeBlock from "@/components/CodeBlock";
import SkipLockedSimulator from "@/components/SkipLockedSimulator";
import { ArrowRight, Terminal, Zap, Database, Layers, ShieldCheck } from "lucide-react";

export default function LandingPage() {
  const [isSearchOpen, setIsSearchOpen] = useState(false);

  return (
    <div className="min-h-screen bg-bgBase text-textMain flex flex-col">
      <Navbar onOpenSearch={() => setIsSearchOpen(true)} />
      <SearchModal isOpen={isSearchOpen} onClose={() => setIsSearchOpen(false)} />

      {/* Hero Section */}
      <main className="flex-1">
        <section className="max-w-6xl mx-auto px-4 sm:px-6 lg:px-8 pt-20 pb-16 text-center">
          {/* Top Engine Status Monospace Banner */}
          <div className="inline-flex items-center gap-2 bg-[#141214] border border-borderColor px-4 py-2 rounded text-[11px] font-mono text-textMuted mb-10 shadow-sm">
            <span className="w-2 h-2 rounded-full bg-stateSuccess"></span>
            <span>WAL_EPOCH: 0x4F</span>
            <span className="text-[#3d3330]">|</span>
            <span className="text-brandActiveCursor font-semibold">FOR UPDATE SKIP LOCKED</span>
            <span className="text-[#3d3330]">|</span>
            <span>POSTGRESQL 15+ NATIVE</span>
          </div>

          <h1 className="font-display text-4xl sm:text-6xl font-bold tracking-tight text-white max-w-4xl mx-auto leading-[1.2]">
            The Lock-Free Workload Fabric for PostgreSQL.
          </h1>

          <p className="mt-8 text-base sm:text-lg text-[#a89d96] max-w-2xl mx-auto font-sans leading-[1.85]">
            Eliminate Redis and RabbitMQ operational overhead. Execute atomic, non-blocking queue polling, transactional audit logging, and lease-based crash recovery inside your existing database.
          </p>

          {/* CTA Buttons */}
          <div className="mt-10 flex flex-col sm:flex-row items-center justify-center gap-4 font-mono text-xs">
            <Link
              href="/docs"
              className="w-full sm:w-auto bg-brandAccent hover:bg-brandAccentHover text-white font-bold px-6 py-3.5 rounded flex items-center justify-center gap-2 transition shadow-md"
            >
              <span>EXPLORE ARCHITECTURE</span>
              <ArrowRight className="w-3.5 h-3.5" />
            </Link>

            <a
              href="http://localhost:8080"
              target="_blank"
              rel="noopener noreferrer"
              className="w-full sm:w-auto bg-[#141214] border border-borderColor hover:border-brandAccent text-textMain font-semibold px-6 py-3.5 rounded flex items-center justify-center gap-2 transition"
            >
              <Terminal className="w-3.5 h-3.5 text-stateSuccess" />
              <span>LAUNCH OPERATIONS CONSOLE</span>
            </a>
          </div>

          {/* Signature Interactive Centerpiece: SKIP LOCKED Simulator */}
          <div className="mt-16 max-w-4xl mx-auto text-left">
            <div className="mb-4 flex items-center justify-between text-xs font-mono text-textMuted">
              <span className="flex items-center gap-2">
                <span className="w-2 h-2 rounded-full bg-brandAccent animate-pulse"></span>
                <span className="text-[#f2ede4] font-semibold">SIGNATURE ENGINE SIMULATOR</span>
              </span>
              <span className="text-[11px] text-[#8f837c]">INTERACTIVE — REAL-TIME CONCURRENCY SIMULATOR</span>
            </div>
            <SkipLockedSimulator />
          </div>
        </section>

        {/* 4 Core Distributed Architecture Pillars */}
        <section className="max-w-6xl mx-auto px-4 sm:px-6 lg:px-8 py-20 border-t border-borderColor">
          <div className="text-center mb-14">
            <div className="text-[11.5px] font-mono uppercase text-brandActiveCursor font-bold tracking-wider mb-2">
              CORE SYSTEM CAPABILITIES
            </div>
            <h2 className="font-display text-2xl sm:text-3xl font-bold text-white mt-1">
              Built on Database Internals & Immutable Logs
            </h2>
            <p className="text-[#a89d96] text-sm sm:text-base mt-3 max-w-xl mx-auto leading-relaxed">
              Everything required for multi-tenant distributed execution without distributed dual-write hazards.
            </p>
          </div>

          <div className="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-4 gap-6">
            <div className="bg-[#121010] border border-borderColor p-6 rounded-lg shadow-sm">
              <div className="w-9 h-9 bg-[#1c1817] border border-borderColor rounded flex items-center justify-center text-brandActiveCursor mb-4 font-mono">
                <Zap className="w-4 h-4" />
              </div>
              <h3 className="font-display font-semibold text-base text-white mb-2">
                SKIP LOCKED
              </h3>
              <p className="text-[#a89d96] text-xs leading-[1.8]">
                Non-blocking concurrent tuple reservations across worker threads with zero lock serialization.
              </p>
            </div>

            <div className="bg-[#121010] border border-borderColor p-6 rounded-lg shadow-sm">
              <div className="w-9 h-9 bg-[#1c1817] border border-borderColor rounded flex items-center justify-center text-stateSuccess mb-4 font-mono">
                <Database className="w-4 h-4" />
              </div>
              <h3 className="font-display font-semibold text-base text-white mb-2">
                Transactional Audit Log
              </h3>
              <p className="text-[#a89d96] text-xs leading-[1.8]">
                Enqueue tasks and record lifecycle events in the exact same SQL transaction. 100% dual-write proof.
              </p>
            </div>

            <div className="bg-[#121010] border border-borderColor p-6 rounded-lg shadow-sm">
              <div className="w-9 h-9 bg-[#1c1817] border border-borderColor rounded flex items-center justify-center text-[#e29377] mb-4 font-mono">
                <Layers className="w-4 h-4" />
              </div>
              <h3 className="font-display font-semibold text-base text-white mb-2">
                PostgreSQL Queue Telemetry
              </h3>
              <p className="text-[#a89d96] text-xs leading-[1.8]">
                Consistent per-queue counters and DLQ metrics computed directly from PostgreSQL without projection drift.
              </p>
            </div>

            <div className="bg-[#121010] border border-borderColor p-6 rounded-lg shadow-sm">
              <div className="w-9 h-9 bg-[#1c1817] border border-borderColor rounded flex items-center justify-center text-stateWarning mb-4 font-mono">
                <ShieldCheck className="w-4 h-4" />
              </div>
              <h3 className="font-display font-semibold text-base text-white mb-2">
                Lease Fencing &amp; Sweeper
              </h3>
              <p className="text-[#a89d96] text-xs leading-[1.8]">
                Visibility timeouts automatically requeue crashed jobs while worker fencing blocks stale completions.
              </p>
            </div>
          </div>
        </section>

        {/* Quickstart Terminal Section */}
        <section className="max-w-6xl mx-auto px-4 sm:px-6 lg:px-8 py-20 border-t border-borderColor">
          <div className="max-w-3xl mx-auto">
            <div className="text-center mb-10">
              <h2 className="font-display text-2xl sm:text-3xl font-bold text-white">
                5-Minute Production Quickstart
              </h2>
              <p className="text-[#a89d96] text-sm mt-2 leading-relaxed">
                Launch PostgreSQL and run the multi-threaded Java Client SDK demo.
              </p>
            </div>

            <CodeBlock
              filename="Terminal Quickstart"
              language="bash"
              code={`# 1. Launch PostgreSQL
docker-compose up -d

# 2. Compile & start Evora Distributed Queue Engine
EVORA_API_KEY=dev-secret mvn clean compile exec:java -Dexec.mainClass="com.evora.EvoraApplication"

# 3. Run multi-threaded Client SDK worker demo
EVORA_API_KEY=dev-secret mvn exec:java -Dexec.mainClass="com.evora.demo.EvoraWorkerDemo"`}
            />
          </div>
        </section>
      </main>

      {/* Footer */}
      <footer className="border-t border-borderColor py-10 bg-[#070607] text-xs font-mono text-[#8f837c]">
        <div className="max-w-6xl mx-auto px-4 sm:px-6 lg:px-8 flex flex-col sm:flex-row items-center justify-between gap-4">
          <div>
            <span>EVORA WORKLOAD FABRIC — POSTGRESQL FOR UPDATE SKIP LOCKED</span>
          </div>
          <div className="flex items-center gap-6">
            <Link href="/docs" className="hover:text-brandActiveCursor transition">
              Documentation
            </Link>
            <Link href="/docs/api-reference" className="hover:text-brandActiveCursor transition">
              REST API
            </Link>
            <a
              href="https://github.com/jhanvi857/Evora"
              target="_blank"
              rel="noopener noreferrer"
              className="hover:text-brandActiveCursor transition"
            >
              GitHub
            </a>
          </div>
        </div>
      </footer>
    </div>
  );
}
